package com.cretas.aims.util;

public final class ChineseNumerals {
    private ChineseNumerals() {}

    // Keep the training subset in sync with Python. Read-side masking also covers these variants.
    public static final String CHARACTERS =
            com.cretas.aims.service.consent.TrainingValueRules.CN + "亿億兩廿卅卌俩仨";
}
