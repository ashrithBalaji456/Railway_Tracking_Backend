package com.example.railtracker.util;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wikipedia-verified platform counts for major Indian Railways junctions, terminals, and centrals.
 * Stations not listed here never fabricate a fixed count: the corridor schematic defaults to a
 * 2-track line and auto-expands strictly from observed real assigned platforms.
 */
public final class StationPlatformCatalog {

    private static final Pattern PLATFORM_NUM_PATTERN = Pattern.compile("(\\d+)");

    private static final Map<String, Integer> VERIFIED_PLATFORM_COUNTS = Map.ofEntries(
            Map.entry("HWH", 24),   // Howrah Jn (Old 1-16 + New 17-24)
            Map.entry("SDAH", 21),  // Sealdah
            Map.entry("CSMT", 18),  // Chhatrapati Shivaji Maharaj Terminus
            Map.entry("MAS", 17),   // MGR Chennai Central (12 main + 5 suburban)
            Map.entry("NDLS", 16),  // New Delhi
            Map.entry("DLI", 16),   // Old Delhi Jn
            Map.entry("DR", 14),    // Dadar (7 CR + 7 WR)
            Map.entry("ADI", 13),   // Ahmedabad Jn (incl. 2A)
            Map.entry("BSB", 11),   // Varanasi Jn
            Map.entry("MS", 11),    // Chennai Egmore
            Map.entry("SC", 10),    // Secunderabad Jn
            Map.entry("BZA", 10),   // Vijayawada Jn
            Map.entry("SBC", 10),   // KSR Bengaluru
            Map.entry("CNB", 10),   // Kanpur Central
            Map.entry("PRYJ", 10),  // Prayagraj Jn
            Map.entry("PNBE", 10),  // Patna Jn
            Map.entry("GKP", 10),   // Gorakhpur Jn
            Map.entry("KGP", 10),   // Kharagpur Jn
            Map.entry("CHZ", 9),    // Charlapalli
            Map.entry("LKO", 9),    // Lucknow Charbagh NR
            Map.entry("MMCT", 9),   // Mumbai Central (5 mainline + 4 suburban)
            Map.entry("NZM", 9),    // Hazrat Nizamuddin
            Map.entry("VSKP", 8),   // Visakhapatnam Jn
            Map.entry("DDU", 8),    // Pt. Deen Dayal Upadhyaya Jn
            Map.entry("VGLJ", 8),   // Virangana Lakshmibai Jhansi
            Map.entry("JHS", 8),    // Jhansi legacy alias
            Map.entry("NGP", 8),    // Nagpur Jn
            Map.entry("ET", 7),     // Itarsi Jn
            Map.entry("LTT", 7),    // Lokmanya Tilak Terminus
            Map.entry("BDTS", 7),   // Bandra Terminus
            Map.entry("ANVT", 7),   // Anand Vihar Terminal
            Map.entry("MDU", 7),    // Madurai Jn
            Map.entry("GHY", 7),    // Guwahati
            Map.entry("GTL", 7),    // Guntakal Jn
            Map.entry("SMVB", 7),   // SMVT Bengaluru
            Map.entry("HYB", 6),    // Hyderabad Deccan (Nampally)
            Map.entry("YPR", 6),    // Yesvantpur Jn
            Map.entry("TPTY", 6),   // Tirupati
            Map.entry("PUNE", 6),   // Pune Jn
            Map.entry("BRC", 6),    // Vadodara Jn
            Map.entry("CBE", 6),    // Coimbatore Jn
            Map.entry("ERS", 6),    // Ernakulam Jn
            Map.entry("BBS", 6),    // Bhubaneswar
            Map.entry("BPL", 6),    // Bhopal Jn
            Map.entry("AGC", 6),    // Agra Cantt
            Map.entry("KCG", 5),    // Kacheguda
            Map.entry("RU", 5),     // Renigunta Jn
            Map.entry("GDR", 5),    // Gudur Jn
            Map.entry("RJY", 5),    // Rajahmundry
            Map.entry("BPQ", 5),    // Balharshah
            Map.entry("JP", 5),     // Jaipur Jn
            Map.entry("TVC", 5),    // Thiruvananthapuram Central
            Map.entry("SUR", 5),    // Solapur
            Map.entry("WL", 4),     // Warangal
            Map.entry("ST", 4),     // Surat
            Map.entry("NLR", 4),    // Nellore
            Map.entry("KZJ", 3),    // Kazipet Jn
            Map.entry("KMT", 2)     // Khammam
    );

    private StationPlatformCatalog() {}

    public static Integer getVerifiedPlatformCount(String stationCode) {
        if (stationCode == null || stationCode.isBlank()) return null;
        return VERIFIED_PLATFORM_COUNTS.get(stationCode.trim().toUpperCase());
    }

    /**
     * Parses a platform string like "4", "PF 4", or "2A" into a positive integer (1..30), else null.
     */
    public static Integer parsePlatformNumber(String platform) {
        if (platform == null || platform.isBlank()) return null;
        Matcher m = PLATFORM_NUM_PATTERN.matcher(platform.trim());
        if (!m.find()) return null;
        try {
            int val = Integer.parseInt(m.group(1));
            return (val >= 1 && val <= 30) ? val : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
