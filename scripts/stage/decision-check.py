"""Offline registry assertion and quota readout for the pinned stage."""
import datetime
import os
import sqlite3
import sys

def assert_registry(router):
    pair = ("aliyun_c_vl", "glm-5.4")
    assert all(model != "glm-5.4" for _, model in router._decision_pool())
    assert all(model != "glm-5.4" for _, model in router._SLOT_POOLS[router.SLOT.DECISION])
    assert router.DECISION_ALIYUN_ALLOWLIST[pair[0]][pair[1]][0] == "compatible"
    assert not router.glm_choice_enabled()
    assert not router._glm_accounts()


if __name__ == '__main__' and sys.argv[1] == "assert":
    os.environ.pop("AI_DECISION_GLM_ENABLED", None)
    os.environ.pop("STAGE_DECISION_PROVIDER", None)
    from common import llm_router as router
    assert_registry(router)
elif __name__ == '__main__' and sys.argv[1] == "count":
    path = sys.argv[2]
    if not os.path.exists(path):
        print(0)
    else:
        day = (datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(hours=8)).date().isoformat()
        with sqlite3.connect(f"file:{path}?mode=ro", uri=True) as db:
            row = db.execute("SELECT count FROM calls WHERE day = ?", (day,)).fetchone()
            value = row[0] if row else 0
            assert isinstance(value, int) and 0 <= value <= 60
            print(value)
