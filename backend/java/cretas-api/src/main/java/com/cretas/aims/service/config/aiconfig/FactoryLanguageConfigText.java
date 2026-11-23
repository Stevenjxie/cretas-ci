package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.RequestLocaleContext;

/** Server-owned copy for this contract, selected by the already-resolved request language. */
public enum FactoryLanguageConfigText {
    CHINESE("简体中文", "Simplified Chinese", "Cinese semplificato"),
    ENGLISH("英文", "English", "Inglese"),
    ITALIAN("意大利文", "Italian", "Italiano"),
    CHOOSE("请选择一种本厂默认语言。", "Choose one default language for this factory.",
            "Scegli una lingua predefinita per questo stabilimento."),
    PREVIEW("将本厂默认语言从%s改为%s。", "Change the factory default language from %s to %s.",
            "Cambia la lingua predefinita dello stabilimento da %s a %s."),
    IMPACT("未设置个人语言偏好的用户会使用新的工厂默认语言。已有个人语言偏好仍然有效。",
            "Users with no personal language preference will use the new factory default. Existing personal preferences still apply.",
            "Gli utenti senza una preferenza personale useranno la nuova lingua predefinita. Le preferenze personali già impostate restano valide."),
    CONFIRM("确认变更", "Confirm change", "Conferma modifica"),
    CANCEL("取消", "Cancel", "Annulla"),
    CANCELLED("已取消语言变更。", "The language change was cancelled.", "La modifica della lingua è stata annullata."),
    CANNOT_CANCEL("无法取消，请查看操作结果。", "This change cannot be cancelled. Check the operation result.",
            "Impossibile annullare la modifica. Controlla l'esito dell'operazione."),
    SAVED("本厂默认语言已从%s改为%s。", "The factory default language changed from %s to %s.",
            "La lingua predefinita dello stabilimento è passata da %s a %s."),
    RESTORED("本厂默认语言已从%s恢复为%s。", "The factory default language was restored from %s to %s.",
            "La lingua predefinita dello stabilimento è stata ripristinata da %s a %s."),
    SAME("本厂默认语言已经是%s。", "The factory default language is already %s.",
            "La lingua predefinita dello stabilimento è già %s."),
    MISSING("本厂尚无设置记录。请先在工厂设置中完成初始化。",
            "This factory has no settings record. Initialize it in Factory Settings first.",
            "Lo stabilimento non ha ancora una configurazione. Inizializzala nelle impostazioni dello stabilimento."),
    INVALID_CURRENT("本厂保存的默认语言不受支持。请先在工厂设置中修正语言。",
            "The saved factory default is unsupported. Correct it in Factory Settings first.",
            "La lingua predefinita salvata non è supportata. Correggila nelle impostazioni dello stabilimento."),
    CONFLICT("工厂设置已变化，请重新预览。", "Factory settings changed. Create a new preview.",
            "Le impostazioni dello stabilimento sono cambiate. Crea una nuova anteprima."),
    UNDO_UNAVAILABLE("该操作无法撤销，或工厂设置已经变化。请查看当前设置。",
            "This operation cannot be undone, or the factory settings changed. Check the current settings.",
            "L'operazione non può essere annullata oppure le impostazioni sono cambiate. Controlla le impostazioni attuali."),
    REPREVIEW("请查看当前工厂设置并生成新的预览，再确认变更。",
            "Check the current factory settings and create a new preview before confirming.",
            "Controlla le impostazioni attuali e crea una nuova anteprima prima di confermare."),
    CHECK_RECEIPT("如有操作编号，请先查询回执，再决定是否重新预览。",
            "If you have an operation ID, check its receipt before creating a new preview.",
            "Se hai l'identificativo dell'operazione, controlla la ricevuta prima di creare una nuova anteprima."),
    UNVERIFIED("暂时无法核实语言变更结果。", "The language change result could not be verified.",
            "Impossibile verificare l'esito della modifica della lingua."),
    INVALID_TOKEN("确认凭证无效、已过期或与本次操作不符。",
            "The confirmation has expired, is invalid, or does not match this operation.",
            "La conferma è scaduta, non è valida o non corrisponde a questa operazione."),
    RECEIPT_MISSING("未找到这次语言变更的回执。", "No receipt was found for this language change.",
            "Non è stata trovata una ricevuta per questa modifica della lingua."),
    FORBIDDEN("只有本厂获授权的管理员可以调整默认语言。",
            "Only authorized administrators of this factory can change its default language.",
            "Solo gli amministratori autorizzati dello stabilimento possono cambiarne la lingua predefinita."),
    UNSUPPORTED("请选择简体中文、英文或意大利文。", "Choose Simplified Chinese, English, or Italian.",
            "Scegli cinese semplificato, inglese o italiano."),
    BAD_FIELDS("请检查本次配置请求的字段。", "Check the fields for this settings request.",
            "Controlla i campi della richiesta di configurazione."),
    BAD_UTTERANCE("请输入本次设置请求的原话，最多 1000 字符。",
            "Enter the original request in at most 1,000 characters.",
            "Inserisci la richiesta originale usando al massimo 1.000 caratteri."),
    EGRESS_REFUSED("这段原话无法安全发送给 AI，请直接选择语言。",
            "This request cannot be safely sent to AI. Choose a language directly.",
            "La richiesta non può essere inviata all'IA in sicurezza. Scegli direttamente una lingua."),
    MODEL_UNAVAILABLE("AI 识别暂不可用，请直接选择语言或稍后重试。",
            "AI recognition is unavailable. Choose a language directly or try again later.",
            "Il riconoscimento IA non è disponibile. Scegli direttamente una lingua o riprova più tardi.");

    private final String zh;
    private final String en;
    private final String it;

    FactoryLanguageConfigText(String zh, String en, String it) {
        this.zh = zh;
        this.en = en;
        this.it = it;
    }

    public String text(Object... arguments) {
        String template = switch (RequestLocaleContext.currentLanguage()) {
            case "en-US" -> en;
            case "it-IT" -> it;
            default -> zh;
        };
        return template.formatted(arguments);
    }

    public BusinessException error(int status, String code) {
        return new BusinessException(status, text()).withCode(code);
    }
}
