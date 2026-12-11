package com.cretas.aims.i18n;

import java.util.Map;

/** Interprets the stored supplier-delivery OCR error at the API read boundary. */
public final class SupplierDeliveryOcrMessages {
    public static final String FAILED = "deliveryNote.ocrFailed";
    public static final String EMPTY = "deliveryNote.ocrEmpty";
    public static final String UNREADABLE = "deliveryNote.ocrUnreadable";

    // These are historical database values. Keep them even if the display catalogs are edited.
    private static final Map<String, String> STORED_KEYS = Map.ofEntries(
            Map.entry(FAILED, FAILED),
            Map.entry("送货单识别失败，请重拍或手动填写行项。", FAILED),
            Map.entry("The delivery note could not be read. Retake the photo or enter the lines manually.", FAILED),
            Map.entry("Impossibile leggere il documento di consegna. Scatta un’altra foto o inserisci le righe a mano.", FAILED),
            Map.entry(EMPTY, EMPTY),
            Map.entry("没有识别到送货单行项，请手动填写。", EMPTY),
            Map.entry("No delivery note lines were found. Please enter them manually.", EMPTY),
            Map.entry("Non sono state trovate righe. Inseriscile a mano.", EMPTY),
            Map.entry(UNREADABLE, UNREADABLE),
            Map.entry("无法从识别结果中提取 JSON, 请手动填写行项", UNREADABLE),
            Map.entry("识别结果无法读取，请手动校对行项。", UNREADABLE),
            Map.entry("The recognition result could not be read. Please review the lines manually.", UNREADABLE),
            Map.entry("Impossibile leggere il risultato. Controlla le righe manualmente.", UNREADABLE)
    );

    private SupplierDeliveryOcrMessages() {
    }

    public static String localize(String stored) {
        if (stored == null) {
            return null;
        }
        String key = STORED_KEYS.get(stored);
        if (key == null && stored.startsWith("OCR 识别失败: ")) {
            key = FAILED;
        }
        if (key == null && stored.startsWith("解析失败: ") && stored.endsWith(" — 请手动校对行项")) {
            key = UNREADABLE;
        }
        return key == null ? stored : ErrorMessages.text(key);
    }
}
