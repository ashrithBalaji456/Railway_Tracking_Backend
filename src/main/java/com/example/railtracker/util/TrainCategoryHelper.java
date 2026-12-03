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
}
