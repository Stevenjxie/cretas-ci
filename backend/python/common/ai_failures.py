"""Request-scoped failure messages, including generators consumed after dispatch."""
from contextvars import ContextVar

from starlette.datastructures import Headers

from common.locale import ACCEPT_LANGUAGE, DEFAULT_LANGUAGE, resolve_locale

_language = ContextVar("ai_failure_locale", default=DEFAULT_LANGUAGE)


class AiFailureLocaleMiddleware:
    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        token = _language.set(resolve_locale(Headers(scope=scope).get(ACCEPT_LANGUAGE)))
        try:
            await self.app(scope, receive, send)
        finally:
            _language.reset(token)


MESSAGES = {
    "chat": {
        "zh-CN": "AI对话处理失败，请稍后重试",
        "en-US": "The AI chat failed. Please try again later.",
        "it-IT": "La chat con l’AI non è riuscita. Riprova più tardi.",
    },
    "processing": {
        "zh-CN": "处理失败，请稍后重试",
        "en-US": "Processing failed. Please try again later.",
        "it-IT": "Elaborazione non riuscita. Riprova più tardi.",
    },
    "platform": {
        "zh-CN": "AI 分析没有发出：平台账号不能直接对工厂数据做 AI 分析",
        "en-US": "Analysis was not sent. Platform accounts cannot directly analyse factory data with AI.",
        "it-IT": "Analisi non inviata. Gli account della piattaforma non possono analizzare direttamente i dati della fabbrica con l’AI.",
    },
    "factory": {
        "zh-CN": "AI 分析没有发出：无法确定这份数据属于哪家工厂，请登录后重试",
        "en-US": "Analysis was not sent because the factory could not be identified. Sign in and try again.",
        "it-IT": "Analisi non inviata perché non è stato possibile identificare la fabbrica. Accedi e riprova.",
    },
    "privacy": {
        "zh-CN": "AI 分析没有发出：发给模型前的脱敏没有完成，请稍后重试",
        "en-US": "Analysis was not sent because sensitive data could not be removed. Please try again later.",
        "it-IT": "Analisi non inviata perché non è stato possibile rimuovere i dati sensibili. Riprova più tardi.",
    },
    "decision": {
        "zh-CN": "云端决策模型已停用",
        "en-US": "The cloud decision model is disabled.",
        "it-IT": "Il modello decisionale cloud è disattivato.",
    },
    "rerank": {
        "zh-CN": "文档重排暂不可用：已停用云端模型，本地没有可用的重排模型",
        "en-US": "Document reranking is unavailable. Cloud models are disabled and no local reranker is available.",
        "it-IT": "Riordinamento dei documenti non disponibile. I modelli cloud sono disattivati e non esiste un’alternativa locale.",
    },
    "quota": {
        "zh-CN": "知识库问答暂不可用：云端聊天模型额度已用完，本地模型也未能回答，请稍后再试。",
        "en-US": "The cloud chat quota is exhausted and local AI could not answer. Please try again later.",
        "it-IT": "La quota della chat cloud è esaurita e l’AI locale non ha potuto rispondere. Riprova più tardi.",
    },
    "local_unavailable": {
        "zh-CN": "AI 服务暂时不可用，请联系管理员。",
        "en-US": "The AI service is temporarily unavailable. Please contact your administrator.",
        "it-IT": "Il servizio AI è temporaneamente non disponibile. Contatta l’amministratore.",
    },
    "busy": {
        "zh-CN": "AI 正忙，请稍后再试",
        "en-US": "AI is busy. Please try again later.",
        "it-IT": "L’AI è occupata. Riprova più tardi.",
    },
    "unavailable": {
        "zh-CN": "AI服务暂时不可用，请稍后重试",
        "en-US": "The AI service is temporarily unavailable. Please try again later.",
        "it-IT": "Il servizio AI è temporaneamente non disponibile. Riprova più tardi.",
    },
    "miniService": {
        "zh-CN": "本地 AI 通道暂时不可用，请稍后重试",
        "en-US": "Local AI is temporarily unavailable. Please try again later.",
        "it-IT": "L’AI locale è temporaneamente non disponibile. Riprova più tardi.",
    },
    "miniIncomplete": {
        "zh-CN": "本地 AI 回答未完整完成，请重试",
        "en-US": "The local AI response was incomplete. Please try again.",
        "it-IT": "La risposta dell’AI locale è incompleta. Riprova.",
    },
    "MINI_TIMEOUT": {
        "zh-CN": "本地 AI 响应超时，请重试",
        "en-US": "Local AI timed out. Please try again.",
        "it-IT": "L’AI locale non ha risposto in tempo. Riprova.",
    },
    "MINI_BUSY": {
        "zh-CN": "本地 AI 正忙，请稍后重试",
        "en-US": "Local AI is busy. Please try again later.",
        "it-IT": "L’AI locale è occupata. Riprova più tardi.",
    },
    "MINI_KB_UNAVAILABLE": {
        "zh-CN": "食品知识库暂时无法查询，本次未能核实出处，请稍后重试。",
        "en-US": "The food knowledge base is unavailable. Sources could not be verified. Please try again later.",
        "it-IT": "La banca dati alimentare non è disponibile. Non è stato possibile verificare le fonti. Riprova più tardi.",
    },
    "MINI_UNAVAILABLE": {
        "zh-CN": "本地 AI 没能回答：本地模型服务连不上或返回了无法使用的内容，请稍后重试",
        "en-US": "Local AI could not be reached or returned an invalid response. Please try again later.",
        "it-IT": "L’AI locale non è raggiungibile o ha restituito una risposta non valida. Riprova più tardi.",
    },
    "vision": {
        "zh-CN": "图片识别暂不可用：已停用云端模型，本地没有可用的视觉模型",
        "en-US": "Image recognition is unavailable. Cloud models are disabled and no local vision model is available.",
        "it-IT": "Riconoscimento immagini non disponibile. I modelli cloud sono disattivati e manca un modello visivo locale.",
    },
    "disabled": {
        "zh-CN": "此功能暂不可用，已停用云端模型，本地没有可用的替代模型",
        "en-US": "This feature is unavailable. Cloud models are disabled and there is no local alternative.",
        "it-IT": "Funzione non disponibile. I modelli cloud sono disattivati e non ci sono alternative locali.",
    },
    "redaction": {
        "zh-CN": "AI 请求在发送前脱敏失败，已拦截，未发送任何内容",
        "en-US": "The AI request was blocked because sensitive data could not be removed. Nothing was sent.",
        "it-IT": "La richiesta è stata bloccata perché non è stato possibile rimuovere i dati sensibili. Nessun dato è stato inviato.",
    },
    "visionUnavailable": {
        "zh-CN": "视觉识别模型暂时不可用",
        "en-US": "Image recognition is temporarily unavailable.",
        "it-IT": "Il riconoscimento immagini è temporaneamente non disponibile.",
    },
}


def failure_text(key, locale=None):
    messages = MESSAGES[key]
    return messages.get(locale or _language.get(), messages[DEFAULT_LANGUAGE])
