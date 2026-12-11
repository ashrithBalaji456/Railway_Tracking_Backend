package com.example.railtracker.config;

import com.example.railtracker.entity.Station;
import com.example.railtracker.entity.Train;
import com.example.railtracker.entity.TrainStation;
import com.example.railtracker.repository.StationRepository;
import com.example.railtracker.repository.TrainRepository;
import com.example.railtracker.repository.TrainStationRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.time.LocalTime;
import java.util.*;
import java.util.stream.Collectors;

@Component
@Profile("!test")
public class DataInitializer implements CommandLineRunner {

    private static final Logger logger = LoggerFactory.getLogger(DataInitializer.class);

    private final StationRepository stationRepository;
    private final TrainRepository trainRepository;
    private final TrainStationRepository trainStationRepository;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public DataInitializer(
            StationRepository stationRepository,
            TrainRepository trainRepository,
            TrainStationRepository trainStationRepository,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager) {
        this.stationRepository = stationRepository;
        this.trainRepository = trainRepository;
        this.trainStationRepository = trainStationRepository;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    private static record StationSeedRecord(
            Integer serialNumber,
            String stationCode,
            String stationName,
            String oldCategory,
            String newCategory,
            String division,
            String zone,
            String district,
            String state,
            Double latitude,
            Double longitude
    ) {}

    private static final Map<String, double[]> KNOWN_COORDINATES = Map.ofEntries(
            Map.entry("HYB", new double[]{17.385, 78.486}),
            Map.entry("SC", new double[]{17.439, 78.502}),
            Map.entry("KZJ", new double[]{17.978, 79.521}),
            Map.entry("WL", new double[]{17.969, 79.598}),
            Map.entry("KMT", new double[]{17.250, 80.150}),
            Map.entry("BZA", new double[]{16.506, 80.648}),
            Map.entry("TEL", new double[]{16.241, 80.645}),
            Map.entry("OGL", new double[]{15.503, 80.052}),
            Map.entry("NLR", new double[]{14.449, 79.988}),
            Map.entry("GDR", new double[]{14.108, 79.851}),
            Map.entry("MS", new double[]{13.082, 80.270}),
            Map.entry("MAS", new double[]{13.0827, 80.2707}),
            Map.entry("BPQ", new double[]{19.855, 79.348}),
            Map.entry("NGP", new double[]{21.152, 79.088}),
            Map.entry("ET", new double[]{22.612, 77.785}),
            Map.entry("BPL", new double[]{23.259, 77.412}),
            Map.entry("VGLJ", new double[]{25.448, 78.568}),
            Map.entry("VGLB", new double[]{25.448, 78.568}),
            Map.entry("AGC", new double[]{27.158, 77.994}),
            Map.entry("NDLS", new double[]{28.614, 77.209}),
            Map.entry("HWH", new double[]{22.5839, 88.3428}),
            Map.entry("CSMT", new double[]{18.9401, 72.8353}),
            Map.entry("MMCT", new double[]{18.9696, 72.8193}),
            Map.entry("PUNE", new double[]{18.5284, 73.8739}),
            Map.entry("SBC", new double[]{12.9781, 77.5696}),
            Map.entry("YPR", new double[]{13.0236, 77.5503})
    );

    @Override
    public void run(String... args) throws Exception {
        seedStations();
        seedTrains();
        seedSampleTrains();
    }

    public void seedStations() {
        long currentCount = stationRepository.count();

        logger.info("Checking Indian Railway stations in database (current count: {})...", currentCount);
        try (InputStream is = getClass().getResourceAsStream("/stations_data.json")) {
            if (is == null) {
                logger.error("stations_data.json not found in classpath!");
                return;
            }

            List<StationSeedRecord> records = objectMapper.readValue(is, new TypeReference<List<StationSeedRecord>>() {});
            Set<String> existingCodes = new HashSet<>(stationRepository.findAllStationCodes());

            List<Station> chunk = new ArrayList<>(250);
            int totalNew = 0;

            for (StationSeedRecord r : records) {
                if (r.stationCode() == null || r.stationCode().isBlank()) continue;

                String code = r.stationCode().trim().toUpperCase();
                if (existingCodes.contains(code)) {
                    continue;
                }
                existingCodes.add(code);

                double[] coords = KNOWN_COORDINATES.get(code);
                Double lat = coords != null ? coords[0] : r.latitude();
                Double lon = coords != null ? coords[1] : r.longitude();

                Station st = new Station(
                        r.serialNumber(),
                        code,
                        r.stationName() != null ? r.stationName().trim() : code,
                        r.oldCategory(),
                        r.newCategory(),
                        r.division(),
                        r.zone(),
                        r.district(),
                        r.district() != null ? r.district() : "",
                        r.state(),
                        lat,
                        lon
                );
                chunk.add(st);

                if (chunk.size() >= 250) {
                    List<Station> batchToSave = new ArrayList<>(chunk);
                    transactionTemplate.executeWithoutResult(status -> {
                        stationRepository.saveAll(batchToSave);
                    });
                    totalNew += batchToSave.size();
                    chunk.clear();
                    logger.info("Seeded batch of {} stations (total new: {})", batchToSave.size(), totalNew);
                }
            }

            if (!chunk.isEmpty()) {
                List<Station> batchToSave = new ArrayList<>(chunk);
                transactionTemplate.executeWithoutResult(status -> {
                    stationRepository.saveAll(batchToSave);
                });
                totalNew += batchToSave.size();
                chunk.clear();
                logger.info("Seeded final batch of {} stations (total new: {})", batchToSave.size(), totalNew);
            }

            if (totalNew > 0) {
                logger.info("Successfully seeded {} new Indian Railway stations into database!", totalNew);
            }

            // Backfill missing coordinates and sync updated NSG/SG/HG categories for existing stations
            Map<String, double[]> coordsMap = new HashMap<>(KNOWN_COORDINATES);
            Map<String, String> categoryMap = new HashMap<>();
            for (StationSeedRecord r : records) {
                if (r.stationCode() == null) continue;
                String codeKey = r.stationCode().trim().toUpperCase();
                if (r.latitude() != null && r.longitude() != null) {
                    coordsMap.putIfAbsent(codeKey, new double[]{r.latitude(), r.longitude()});
                }
                if (r.newCategory() != null) {
                    String normalized = r.newCategory().trim().toUpperCase().replace("-", "");
                    if (normalized.matches("^(NSG|SG|HG)[1-6]$")) {
                        categoryMap.putIfAbsent(codeKey, normalized);
                    }
                }
            }

            List<Station> existingStations = stationRepository.findAll();
            List<Station> toUpdate = new ArrayList<>();
            for (Station s : existingStations) {
                if (s.getStationCode() == null) continue;
                String codeKey = s.getStationCode().trim().toUpperCase();
                boolean changed = false;

                if (s.getLatitude() == null) {
                    double[] c = coordsMap.get(codeKey);
                    if (c != null) {
                        s.setLatitude(c[0]);
                        s.setLongitude(c[1]);
                        changed = true;
                    }
                }

                String latestCat = categoryMap.get(codeKey);
                if (latestCat != null) {
                    String currentCat = s.getNewCategory() != null ? s.getNewCategory().trim().toUpperCase() : "";
                    if (!latestCat.equals(currentCat)) {
                        s.setNewCategory(latestCat);
                        changed = true;
                    }
                }

                if (changed) {
                    toUpdate.add(s);
                }
            }
            if (!toUpdate.isEmpty()) {
                logger.info("Syncing coordinates/categories for {} existing stations in database...", toUpdate.size());
                transactionTemplate.executeWithoutResult(status -> {
                    stationRepository.saveAll(toUpdate);
                });
                logger.info("Successfully synced {} stations!", toUpdate.size());
            }
        } catch (Exception e) {
            logger.error("Failed to seed stations from stations_data.json", e);
        }
    }

    private static record TrainSeedRecord(
            String trainNumber,
            String trainName,
            String trainType,
            String category,
            String sourceStation,
            String destinationStation,
            Integer distance,
            Integer duration,
            String runningDays,
            String coachPosition,
            Boolean active
    ) {}

    public void seedTrains() {
        long currentCount = trainRepository.count();
        logger.info("Checking Indian Railway trains in database (current count: {})...", currentCount);

        try (InputStream is = getClass().getResourceAsStream("/trains_data.json")) {
            if (is == null) {
                logger.error("trains_data.json not found in classpath!");
                return;
            }

            List<TrainSeedRecord> records = objectMapper.readValue(is, new TypeReference<List<TrainSeedRecord>>() {});
            Set<String> existingNumbers = new HashSet<>(trainRepository.findAllTrainNumbers());

            if (currentCount >= 10700 && existingNumbers.size() >= records.size()) {
                logger.info("Train database is up to date ({} trains). Skipping seed.", currentCount);
                return;
            }

            List<Train> chunk = new ArrayList<>(250);
            int totalNew = 0;

            for (TrainSeedRecord r : records) {
                if (r.trainNumber() == null || r.trainNumber().isBlank()) continue;
                String num = r.trainNumber().trim();

                if (existingNumbers.contains(num)) {
                    continue;
                }
                existingNumbers.add(num);

                Train t = new Train(
                        num,
                        r.trainName() != null ? r.trainName().trim() : "Express",
                        r.trainType() != null ? r.trainType().trim() : "Express",
                        r.category() != null ? r.category().trim() : "EXPRESS",
                        r.sourceStation() != null ? r.sourceStation().trim() : "",
                        r.destinationStation() != null ? r.destinationStation().trim() : "",
                        r.distance(),
                        r.duration(),
                        r.runningDays() != null ? r.runningDays() : "Daily",
                        r.coachPosition()
                );
                if (r.active() != null) {
                    t.setActive(r.active());
                }
                chunk.add(t);

                if (chunk.size() >= 250) {
                    List<Train> batchToSave = new ArrayList<>(chunk);
                    transactionTemplate.executeWithoutResult(status -> {
                        trainRepository.saveAll(batchToSave);
                    });
                    totalNew += batchToSave.size();
                    chunk.clear();
                    logger.info("Seeded batch of {} trains (total new: {})", batchToSave.size(), totalNew);
                }
            }

            if (!chunk.isEmpty()) {
                List<Train> batchToSave = new ArrayList<>(chunk);
                transactionTemplate.executeWithoutResult(status -> {
                    trainRepository.saveAll(batchToSave);
                });
                totalNew += batchToSave.size();
                chunk.clear();
                logger.info("Seeded final batch of {} trains (total new: {})", batchToSave.size(), totalNew);
            }

            if (totalNew > 0) {
                logger.info("Successfully finished seeding {} new Indian Railway trains into database!", totalNew);
            }

            // Backfill source and destination stations for existing trains where missing
            Map<String, TrainSeedRecord> recordMap = new HashMap<>();
            for (TrainSeedRecord r : records) {
                if (r.trainNumber() != null) {
                    recordMap.put(r.trainNumber().trim(), r);
                }
            }

            List<Train> existingTrains = trainRepository.findAll();
            List<Train> toUpdate = new ArrayList<>();
            for (Train t : existingTrains) {
                if (t.getTrainNumber() != null && (t.getSourceStation() == null || t.getSourceStation().isBlank() || t.getDestinationStation() == null || t.getDestinationStation().isBlank())) {
                    TrainSeedRecord rec = recordMap.get(t.getTrainNumber().trim());
                    if (rec != null) {
                        boolean modified = false;
                        if ((t.getSourceStation() == null || t.getSourceStation().isBlank()) && rec.sourceStation() != null && !rec.sourceStation().isBlank()) {
                            t.setSourceStation(rec.sourceStation().trim());
                            modified = true;
                        }
                        if ((t.getDestinationStation() == null || t.getDestinationStation().isBlank()) && rec.destinationStation() != null && !rec.destinationStation().isBlank()) {
                            t.setDestinationStation(rec.destinationStation().trim());
                            modified = true;
                        }
                        if (modified) {
                            toUpdate.add(t);
                        }
                    }
                }
            }
            if (!toUpdate.isEmpty()) {
                logger.info("Enriching source/destination stations for {} existing trains...", toUpdate.size());
                transactionTemplate.executeWithoutResult(status -> {
                    trainRepository.saveAll(toUpdate);
                });
                logger.info("Successfully enriched {} existing trains!", toUpdate.size());
            }
        } catch (Exception e) {
            logger.error("Failed to seed trains from trains_data.json", e);
        }
    }

    @Transactional
    public void seedSampleTrains() {
        // Ensure sample trains exist
        Train t12760 = trainRepository.findByTrainNumber("12760").orElseGet(() -> {
            Train t = new Train(
                    "12760",
                    "Charminar Express",
                    "Superfast",
                    "EXPRESS",
                    "HYB",
                    "MS",
                    660,
                    720,
                    "Mon,Tue,Wed,Thu,Fri,Sat,Sun"
            );
            return trainRepository.save(t);
        });

        Train t12626 = trainRepository.findByTrainNumber("12626").orElseGet(() -> {
            Train t = new Train(
                    "12626",
                    "Kerala Express",
                    "Superfast",
                    "EXPRESS",
                    "BZA",
                    "NDLS",
                    1400,
                    1260,
                    "Mon,Tue,Wed,Thu,Fri,Sat,Sun"
            );
            return trainRepository.save(t);
        });

        if (trainStationRepository.count() > 0) {
            logger.info("Sample train halts already seeded. Skipping.");
            return;
        }

        logger.info("Seeding sample train halts for 12760 Charminar Express and 12626 Kerala Express...");

        // Helper to retrieve or create fallback station
        Station hyb = getOrCreateStation("HYB", "Hyderabad Deccan", "Hyderabad", "Telangana", 17.385, 78.486);
        Station sc = getOrCreateStation("SC", "Secunderabad Junction", "Secunderabad", "Telangana", 17.439, 78.502);
        Station kzj = getOrCreateStation("KZJ", "Kazipet Junction", "Kazipet", "Telangana", 17.978, 79.521);
        Station wl = getOrCreateStation("WL", "Warangal", "Warangal", "Telangana", 17.969, 79.598);
        Station kmt = getOrCreateStation("KMT", "Khammam", "Khammam", "Telangana", 17.250, 80.150);
        Station bza = getOrCreateStation("BZA", "Vijayawada Junction", "Vijayawada", "Andhra Pradesh", 16.506, 80.648);
        Station tel = getOrCreateStation("TEL", "Tenali Junction", "Tenali", "Andhra Pradesh", 16.241, 80.645);
        Station ogl = getOrCreateStation("OGL", "Ongole", "Ongole", "Andhra Pradesh", 15.503, 80.052);
        Station nlr = getOrCreateStation("NLR", "Nellore", "Nellore", "Andhra Pradesh", 14.449, 79.988);
        Station gdr = getOrCreateStation("GDR", "Gudur Junction", "Gudur", "Andhra Pradesh", 14.108, 79.851);
        Station ms = getOrCreateStation("MS", "Chennai Egmore", "Chennai", "Tamil Nadu", 13.082, 80.270);

        Station bpq = getOrCreateStation("BPQ", "Balharshah Junction", "Balharshah", "Maharashtra", 19.855, 79.348);
        Station ngp = getOrCreateStation("NGP", "Nagpur Junction", "Nagpur", "Maharashtra", 21.152, 79.088);
        Station et = getOrCreateStation("ET", "Itarsi Junction", "Itarsi", "Madhya Pradesh", 22.612, 77.785);
        Station bpl = getOrCreateStation("BPL", "Bhopal Junction", "Bhopal", "Madhya Pradesh", 23.259, 77.412);
        Station vglj = getOrCreateStation("VGLJ", "VGL Jhansi Junction", "Jhansi", "Uttar Pradesh", 25.448, 78.568);
        Station agc = getOrCreateStation("AGC", "Agra Cantt", "Agra", "Uttar Pradesh", 27.158, 77.994);
        Station ndls = getOrCreateStation("NDLS", "New Delhi", "New Delhi", "Delhi", 28.614, 77.209);

        // 3. Create Halts for Train 12760 (Charminar Express)
        TrainStation ts1 = new TrainStation(t12760, hyb, 1, null, LocalTime.of(18, 0), 0, 0, 0, "STOPPING", true);
        TrainStation ts2 = new TrainStation(t12760, sc, 2, LocalTime.of(18, 20), LocalTime.of(18, 40), 0, 0, 20, "STOPPING", true);
        TrainStation ts3 = new TrainStation(t12760, kzj, 3, LocalTime.of(20, 30), LocalTime.of(20, 30), 0, 0, 0, "PASS_THROUGH", false);
        TrainStation ts4 = new TrainStation(t12760, wl, 4, LocalTime.of(20, 50), LocalTime.of(20, 55), 0, 0, 5, "STOPPING", true);
        TrainStation ts5 = new TrainStation(t12760, kmt, 5, LocalTime.of(21, 45), LocalTime.of(21, 45), 0, 0, 0, "PASS_THROUGH", false);
        TrainStation ts6 = new TrainStation(t12760, bza, 6, LocalTime.of(23, 20), LocalTime.of(23, 35), 0, 0, 15, "STOPPING", true);
        TrainStation ts7 = new TrainStation(t12760, tel, 7, LocalTime.of(0, 10), LocalTime.of(0, 12), 1, 1, 2, "STOPPING", true);
        TrainStation ts8 = new TrainStation(t12760, ogl, 8, LocalTime.of(1, 30), LocalTime.of(1, 30), 1, 1, 0, "PASS_THROUGH", false);
        TrainStation ts9 = new TrainStation(t12760, nlr, 9, LocalTime.of(3, 0), LocalTime.of(3, 2), 1, 1, 2, "STOPPING", true);
        TrainStation ts10 = new TrainStation(t12760, gdr, 10, LocalTime.of(3, 40), LocalTime.of(3, 40), 1, 1, 0, "PASS_THROUGH", false);
        TrainStation ts11 = new TrainStation(t12760, ms, 11, LocalTime.of(6, 0), null, 1, 1, 0, "STOPPING", true);

        // 4. Create Halts for Train 12626 (Kerala Express)
        TrainStation tsK1 = new TrainStation(t12626, bza, 1, null, LocalTime.of(1, 15), 1, 1, 0, "STOPPING", true);
        TrainStation tsK2 = new TrainStation(t12626, wl, 2, LocalTime.of(3, 30), LocalTime.of(3, 35), 1, 1, 5, "STOPPING", true);
        TrainStation tsK3 = new TrainStation(t12626, kzj, 3, LocalTime.of(3, 50), LocalTime.of(3, 50), 1, 1, 0, "PASS_THROUGH", false);
        TrainStation tsK4 = new TrainStation(t12626, bpq, 4, LocalTime.of(7, 30), LocalTime.of(7, 40), 1, 1, 10, "STOPPING", true);
        TrainStation tsK5 = new TrainStation(t12626, ngp, 5, LocalTime.of(10, 50), LocalTime.of(11, 0), 1, 1, 10, "STOPPING", true);
        TrainStation tsK6 = new TrainStation(t12626, et, 6, LocalTime.of(15, 30), LocalTime.of(15, 30), 1, 1, 0, "PASS_THROUGH", false);
        TrainStation tsK7 = new TrainStation(t12626, bpl, 7, LocalTime.of(17, 10), LocalTime.of(17, 15), 1, 1, 5, "STOPPING", true);
        TrainStation tsK8 = new TrainStation(t12626, vglj, 8, LocalTime.of(21, 0), LocalTime.of(21, 0), 1, 1, 0, "PASS_THROUGH", false);
        TrainStation tsK9 = new TrainStation(t12626, agc, 9, LocalTime.of(0, 30), LocalTime.of(0, 35), 2, 2, 5, "STOPPING", true);
        TrainStation tsK10 = new TrainStation(t12626, ndls, 10, LocalTime.of(3, 30), null, 2, 2, 0, "STOPPING", true);

        trainStationRepository.saveAll(List.of(
                ts1, ts2, ts3, ts4, ts5, ts6, ts7, ts8, ts9, ts10, ts11,
                tsK1, tsK2, tsK3, tsK4, tsK5, tsK6, tsK7, tsK8, tsK9, tsK10
        ));

        logger.info("Railway sample train halts initialization complete!");
    }

    private Station getOrCreateStation(String code, String defaultName, String city, String state, double lat, double lon) {
        return stationRepository.findByStationCode(code)
                .map(s -> {
                    if (s.getLatitude() == null) {
                        s.setLatitude(lat);
                        s.setLongitude(lon);
                        return stationRepository.save(s);
                    }
                    return s;
                })
                .orElseGet(() -> {
                    Station s = new Station(code, defaultName, city, state, lat, lon);
                    return stationRepository.save(s);
                });
    }
}



