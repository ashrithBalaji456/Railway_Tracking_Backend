package com.example.railtracker.service;

import com.example.railtracker.client.RailwayDataProvider;
import com.example.railtracker.dto.TrainDto;
import com.example.railtracker.entity.Train;
import com.example.railtracker.repository.TrainRepository;
import com.example.railtracker.util.TrainCategoryHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

/**
 * Periodically synchronizes the full Indian Railways train catalog from
 * RailRadar (GET /v1/lookup/trains/compressed) every 24 hours so newly launched
 * special trains (e.g. 07171) are discovered and stale names/endpoints are healed
 * using a single lightweight API call per day.
 */
@Service
public class TrainCatalogSyncService {

    private static final Logger logger = LoggerFactory.getLogger(TrainCatalogSyncService.class);
    private static final int BATCH_SIZE = 500;

    private final RailwayDataProvider railwayDataProvider;
    private final TrainRepository trainRepository;
    private final TransactionTemplate transactionTemplate;
    private final CacheManager cacheManager;

    @Value("${app.railradar.catalog-sync.enabled:true}")
    private boolean syncEnabled = true;

    private volatile Instant lastSyncedAt;
    private volatile int lastAddedCount = 0;
    private volatile int lastUpdatedCount = 0;
    private volatile int lastFeedCount = 0;
    private volatile String lastStatus = "PENDING";

    public record SyncSummary(int added, int updated, int feedTotal, Instant syncedAt, String status) {}

    @Autowired
    public TrainCatalogSyncService(
            RailwayDataProvider railwayDataProvider,
            TrainRepository trainRepository,
            PlatformTransactionManager transactionManager,
            @Autowired(required = false) CacheManager cacheManager) {
        this.railwayDataProvider = railwayDataProvider;
        this.trainRepository = trainRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.cacheManager = cacheManager;
    }

    /**
     * Runs 45 seconds after startup (after DataInitializer seeding) and then every 24 hours.
     * With UptimeRobot keeping the backend awake 24/7, this consumes 1 RailRadar call per day.
     */
    @Scheduled(
            initialDelayString = "${app.railradar.catalog-sync.initial-delay-ms:45000}",
            fixedRateString = "${app.railradar.catalog-sync.interval-ms:86400000}"
    )
    public void scheduledCatalogSync() {
        if (!syncEnabled) {
            return;
        }
        try {
            syncTrainCatalog();
        } catch (Exception e) {
            lastStatus = "ERROR: " + e.getMessage();
            logger.warn("[TrainCatalogSync] Scheduled 24h sync encountered an error: {}", e.getMessage());
        }
    }

    public synchronized SyncSummary syncTrainCatalog() {
        logger.info("[TrainCatalogSync] Fetching compressed train directory from RailRadar...");
        List<TrainDto> feed = railwayDataProvider.getCompressedTrainsLookup();
        if (feed == null || feed.isEmpty()) {
            lastStatus = "SKIPPED_EMPTY_FEED";
            logger.warn("[TrainCatalogSync] Compressed catalog feed returned 0 trains; preserving existing DB state.");
            return new SyncSummary(0, 0, 0, lastSyncedAt, lastStatus);
        }

        List<Train> existingTrains = trainRepository.findAll();
        Map<String, Train> existingByNum = new HashMap<>(existingTrains.size() * 2);
        for (Train existing : existingTrains) {
            if (existing.getTrainNumber() != null) {
                existingByNum.put(existing.getTrainNumber().trim(), existing);
            }
        }

        Set<String> seenInFeed = new HashSet<>(feed.size() * 2);
        List<Train> toSave = new ArrayList<>();
        int added = 0;
        int updated = 0;

        for (TrainDto dto : feed) {
            if (dto == null || dto.trainNumber() == null || dto.trainNumber().isBlank()) continue;
            String num = dto.trainNumber().trim();
            if (!seenInFeed.add(num)) continue;

            String name = (dto.trainName() != null && !dto.trainName().isBlank()) ? dto.trainName().trim() : "Train " + num;
            String src = dto.sourceStation() != null ? dto.sourceStation().trim().toUpperCase() : "";
            String dst = dto.destinationStation() != null ? dto.destinationStation().trim().toUpperCase() : "";
            String inferredType = TrainCategoryHelper.inferTrainType(num, name);
            String inferredCat = TrainCategoryHelper.determineCategory(num, name, inferredType);

            Train existing = existingByNum.get(num);
            if (existing == null) {
                Train created = new Train(num, name, inferredType, inferredCat, src, dst, null, null, "Daily", null);
                created.setActive(true);
                toSave.add(created);
                added++;
            } else {
                boolean changed = false;
                if (!name.equalsIgnoreCase(existing.getTrainName())) {
                    existing.setTrainName(name);
                    existing.setTrainType(inferredType);
                    existing.setCategory(inferredCat);
                    changed = true;
                } else {
                    if (existing.getTrainType() == null || existing.getTrainType().isBlank()) {
                        existing.setTrainType(inferredType);
                        changed = true;
                    }
                    if (existing.getCategory() == null || existing.getCategory().isBlank()) {
                        existing.setCategory(inferredCat);
                        changed = true;
                    }
                }
                if (!src.isBlank() && !src.equalsIgnoreCase(existing.getSourceStation())) {
                    existing.setSourceStation(src);
                    changed = true;
                }
                if (!dst.isBlank() && !dst.equalsIgnoreCase(existing.getDestinationStation())) {
                    existing.setDestinationStation(dst);
                    changed = true;
                }
                if (!Boolean.TRUE.equals(existing.getActive())) {
                    existing.setActive(true);
                    changed = true;
                }
                if (changed) {
                    toSave.add(existing);
                    updated++;
                }
            }
        }

        for (int i = 0; i < toSave.size(); i += BATCH_SIZE) {
            List<Train> batch = toSave.subList(i, Math.min(i + BATCH_SIZE, toSave.size()));
            transactionTemplate.executeWithoutResult(status -> trainRepository.saveAll(batch));
        }

        lastSyncedAt = Instant.now();
        lastAddedCount = added;
        lastUpdatedCount = updated;
        lastFeedCount = seenInFeed.size();
        lastStatus = "SUCCESS";

        evictSearchAndCatalogCaches();

        logger.info("[TrainCatalogSync] Completed sync: feedTotal={}, added={}, updated={}",
                lastFeedCount, added, updated);
        return new SyncSummary(added, updated, lastFeedCount, lastSyncedAt, lastStatus);
    }

    /**
     * Serves the local database's complete active train list in compact pipe format
     * (NUMBER|Name|Type|Source|Dest) so the frontend directory stays 100% up to date
     * without hitting RailRadar on client requests.
     */
    @Cacheable(value = "trains:catalog", key = "'all'")
    public String getCompactCatalog() {
        List<Train> all = trainRepository.findAll();
        all.sort(Comparator.comparing(t -> t.getTrainNumber() != null ? t.getTrainNumber() : ""));
        StringBuilder sb = new StringBuilder(all.size() * 48);
        for (Train t : all) {
            if (t.getTrainNumber() == null || t.getTrainNumber().isBlank()) continue;
            if (Boolean.FALSE.equals(t.getActive())) continue;
            String num = sanitizeField(t.getTrainNumber());
            String name = sanitizeField(t.getTrainName() != null ? t.getTrainName() : "Train " + num);
            String type = sanitizeField(t.getTrainType() != null ? t.getTrainType() : "Express");
            String src = sanitizeField(t.getSourceStation() != null ? t.getSourceStation() : "");
            String dst = sanitizeField(t.getDestinationStation() != null ? t.getDestinationStation() : "");
            sb.append(num).append('|')
              .append(name).append('|')
              .append(type).append('|')
              .append(src).append('|')
              .append(dst).append('\n');
        }
        return sb.toString();
    }

    public Map<String, Object> getSyncStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("status", lastStatus);
        status.put("lastSyncedAt", lastSyncedAt != null ? lastSyncedAt.toString() : null);
        status.put("lastAddedCount", lastAddedCount);
        status.put("lastUpdatedCount", lastUpdatedCount);
        status.put("lastFeedCount", lastFeedCount);
        status.put("totalTrainsInDb", trainRepository.count());
        status.put("syncEnabled", syncEnabled);
        return status;
    }

    private void evictSearchAndCatalogCaches() {
        if (cacheManager == null) return;
        for (String cacheName : List.of("trains:search", "trains:catalog", "train:details")) {
            try {
                Cache cache = cacheManager.getCache(cacheName);
                if (cache != null) {
                    cache.clear();
                }
            } catch (RuntimeException e) {
                logger.warn("[TrainCatalogSync] Skipped evicting cache '{}' (cache unavailable): {}", cacheName, e.getMessage());
            }
        }
    }

    private String sanitizeField(String value) {
        return value.replace("|", " ").replace("\r", " ").replace("\n", " ").trim();
    }
}
