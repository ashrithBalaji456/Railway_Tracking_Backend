package com.example.railtracker.util;

/**
 * Shared classifier for normalizing Indian Railways train types and categories
 * across catalog sync, external API adapters, and search services.
 */
public final class TrainCategoryHelper {

    private TrainCategoryHelper() {}

    public static String determineCategory(String trainNumber, String trainName, String trainType) {
        String text = ((trainName != null ? trainName : "") + " " + (trainType != null ? trainType : "")).toUpperCase();
        if (text.contains("VANDE BHARAT")) return "VANDE_BHARAT";
        if (text.contains("RAJDHANI")) return "RAJDHANI";
        if (text.contains("SHATABDI")) return "SHATABDI";
        if (text.contains("DURONTO")) return "DURONTO";
        if (text.contains("GARIB RATH")) return "GARIB_RATH";
        if (text.contains("HUMSAFAR")) return "HUMSAFAR";
        if (text.contains("TEJAS")) return "TEJAS";
        if (text.contains("SUPERFAST") || text.contains("SF")) return "SUPERFAST";
        if (text.contains("PASSENGER")) return "PASSENGER";
        if (text.contains("MEMU") || text.contains("DEMU") || text.contains("EMU")) return "SUBURBAN";
        if (text.contains("MAIL")) return "MAIL";
        if (text.contains("SPECIAL") || text.contains("SPL")
                || (trainNumber != null && trainNumber.trim().startsWith("0"))) {
            return "SPECIAL";
        }
        return "EXPRESS";
    }

    public static String inferTrainType(String trainNumber, String trainName) {
        String text = (trainName != null ? trainName : "").toUpperCase();
        if (text.contains("VANDE BHARAT")) return "Vande Bharat";
        if (text.contains("RAJDHANI")) return "Rajdhani";
        if (text.contains("SHATABDI")) return "Shatabdi";
        if (text.contains("DURONTO")) return "Duronto";
        if (text.contains("GARIB RATH")) return "Garib Rath";
        if (text.contains("HUMSAFAR")) return "Humsafar";
        if (text.contains("TEJAS")) return "Tejas";
        if (text.contains("SUPERFAST") || text.contains("SF")) return "Superfast";
        if (text.contains("MEMU")) return "MEMU";
        if (text.contains("DEMU")) return "DEMU";
        if (text.contains("EMU") || text.contains("SUBURBAN")) return "EMU";
        if (text.contains("PASSENGER")) return "Passenger";
        if (text.contains("SPECIAL") || text.contains("SPL")
                || (trainNumber != null && trainNumber.trim().startsWith("0"))) {
            return "Special";
        }
        return "Express";
    }

    /**
     * Resolves a train's confirmed rake type ("LHB", "ICF", "TRAINSET") solely from data
     * stored in the database (explicit rakeType or saved coachPosition string). Returns null
     * if unknown so boards never display guessed or "N/A" labels.
     */
    public static String resolveSavedRakeType(com.example.railtracker.entity.Train train) {
        if (train == null) return null;
        String explicit = normalizeSavedRakeType(train.getRakeType());
        if (explicit != null) return explicit;
        return inferRakeTypeFromCoachPosition(train.getCoachPosition());
    }

    public static String normalizeSavedRakeType(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String up = raw.trim().toUpperCase();
        if (up.contains("LHB")) return "LHB";
        if (up.contains("ICF")) return "ICF";
        if (up.contains("TRAINSET") || up.contains("VANDE")) return "TRAINSET";
        return null;
    }

    public static String inferRakeTypeFromCoachPosition(String coachPosition) {
        if (coachPosition == null || coachPosition.isBlank()) return null;
        String[] tokens = coachPosition.toUpperCase().split("-");
        boolean hasEogOrLpr = false;
        boolean has3E = false;
        boolean hasConventionalSlr = false;
        for (String tok : tokens) {
            String t = tok.trim();
            if (t.isEmpty()) continue;
            if (t.equals("EOG") || t.equals("LPR") || t.equals("LWLRRM") || t.equals("WLRRM") || t.equals("LSLRD") || t.startsWith("DL")) {
                hasEogOrLpr = true;
            } else if (t.matches("M\\d+") || t.equals("3E")) {
                has3E = true;
            } else if (t.equals("SLR") || t.equals("SLRD")) {
                hasConventionalSlr = true;
            }
        }
        if (hasEogOrLpr || has3E) return "LHB";
        if (hasConventionalSlr) return "ICF";
        return null;
    }
}
