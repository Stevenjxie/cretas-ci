"""AI ingress registry. None means the existing chain in the basic cache namespace."""

# Entries are keyed by router source and its mount in main.py. Decisions from
# recommendations are routed via decision_phase in the ranking service.
INGRESS = {
    ("ai/api.py", "/api/ai"): {
        "/intent/match": "decision",
        "/intent/selection": "pass", "/intent/cache/invalidate": "pass",
    },
    ("smartbi/api/chat.py", "/api/chat"): {
        "/general-analysis": "upload", "/general-analysis-stream": "upload",
        "/drill-down": None, "/drill-down-stream": None,
        "/root-cause": None, "/root-cause-stream": None,
        "/benchmark": None, "/benchmark-stream": None,
        "/multi-dimension": None, "/multi-dimension-stream": None, "/health": "pass",
    },
    ("smartbi/api/financial_dashboard.py", "/api/smartbi/financial-dashboard"): {
        "/factory-analysis": "chart", "/factory-recommendations": "chart", "/analyze": "chart",
        "/factory-selection": "pass", "/generate": None, "/batch": None,
        "/templates": "pass", "/export-ppt": "pass", "/export-excel": "pass", "/export-pdf": "pass",
    },
    ("smartbi/api/chart_insight.py", "/api/smartbi"): {
        "/chart-insight": "chart", "/analysis-feedback": "pass", "/insight/feedback": "pass",
    },
    ("smartbi/api/materialized_analytics.py", "/api/smartbi/analytics"): {
        "/cached/{upload_id}": "pass", "/materialize/{upload_id}": None,
        "/reclassify/{upload_id}": None, "/list-factory-templates": "pass",
    },
    ("smartbi/api/gold_reads.py", "/api/smartbi/gold"): {"/analysis-results": "pass"},
    ("factory_assembly/api.py", "/api/platform/factory-assembly"): {"/generate": None},
    ("smartbi/api/synthesis.py", "/api/smartbi/synthesis"): {
        "/comprehensive": "synthesis", "/comprehensive-stream": "synthesis",
    },
    ("smartbi/api/ai_proxy.py", "/api/ai"): {
        "/rule/parse": None, "/state-machine/parse": None, "/intent/classify": None,
        "/intent/parse-data-operation": None, "/form/generate-schema": None,
        "/factory/batch-initialize": None, "/rule/health": "pass", "/intent/health": "pass",
    },
    ("smartbi/api/insight.py", "/api/insight"): {
        "/generate": None, "/generate-stream": None, "/analyze-metrics": None,
        "/quick-summary": None, "/types": "pass",
    },
    ("smartbi/api/chart.py", "/api/chart"): {
        "/build": "pass", "/types": "pass", "/preview": "pass", "/batch": "pass",
        "/themes": "pass", "/recommend": None, "/smart-recommend": None,
        "/smart-recommend/cache-stats": "pass",
    },
    ("llm/api/endpoints.py", "/api/llm"): {
        "/chat": None, "/chat-stream": None, "/tool-call": None, "/intent-classify": None, "/vision": None,
    },
    ("llm/api/f006_boss_question.py", "/api/llm"): {"/f006-boss-question-stream": None},
    ("llm/api/kb_answer.py", "/api/llm"): {"/kb-answer": None},
    ("smartbi/api/field.py", "/api/field"): {
        "/detect": "pass", "/types": "pass", "/map": None, "/chart-config": None,
    },
    ("smartbi/api/excel_async.py", "/api/smartbi/excel"): {
        "/auto-parse-async": None, "/auto-parse-status/{upload_id}": "pass",
    },
    ("smartbi/agent/api.py", "/api/smartbi/insights"): {
        "/custom": None, "/custom/stream": None,
    },
    ("food_kb/api/manual_chat.py", "/api/food-kb"): {
        "/manual-chat": None, "/manual-chat/stream": None, "/manual-chat/related": None,
    },
    ("smartbi/api/production_ai.py", "/api/smartbi"): {
        "/production-commentary": None, "/efficiency-alert": None,
        "/process-recommendation": None, "/photo-quantity-estimate": None,
    },
    ("smartbi/api/excel.py", "/api/excel"): {
        "/analyze-structure": None, "/smart-analyze": None,
        "/analyze-workbook": None, "/analyze-workbook-stream": None,
        "/analyze-sheets": None, "/auto-parse": None, "/extract-context": None,
        "/smart-parse": None, "/smart-parse/match-rule": None,
        "/export/validate": None, "/export/validate-fix": None, "/export/batch/validate": None,
        "/list-sheets": "pass", "/sheets": "pass", "/detect-header": "pass",
        "/detect-regions": "pass", "/preview": "pass", "/auto-parse/feedback": "pass",
        "/export": "pass", "/export/json": "pass", "/export/markdown": "pass",
        "/export/csv": "pass", "/export/metadata": "pass", "/export/batch": "pass",
        "/export/batch/save": "pass", "/raw-export": "pass", "/raw-export/all-sheets": "pass",
        "/uploads": "pass",
    },
}

ROUTES = {prefix + path: mode for (_, prefix), routes in INGRESS.items()
          for path, mode in routes.items() if mode != "pass"}
