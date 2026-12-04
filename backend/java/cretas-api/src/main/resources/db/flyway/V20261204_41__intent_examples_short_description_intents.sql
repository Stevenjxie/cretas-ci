-- INTENT-EMBED-BACKFILL-1204: 5 个描述太短的在用意图没有描述向量 (源文本 < 30 字, 回填按设计跳过),
-- CAMERA_SUBSCRIBE、CAMERA_UNSUBSCRIBE、TRACE_CODE_FORMAT 没有例句, 因此无法召回。
-- SCALE_CALIBRATE 和 SCALE_TROUBLESHOOT 已各有 25 条带向量的例句, 可以召回；
-- 本迁移也为它们补充例句, 重复文本由 ON CONFLICT DO NOTHING 保持幂等。
--
-- 补车间口语例句。向量由 Python 服务启动后自动回填 (ai/intent_embedding_backfill.py,
-- 只补 embedding IS NULL 的例句, 不覆盖已有向量); 此处只插文本, embedding 留 NULL。
-- 候选 SQL 只读 embedding IS NOT NULL 的例句, 所以在回填跑完前这些例句尚不生效。
--
-- 5 个意图都保持在用, 不停用: 目录 (ai/data/factory-intent-catalog.json) 里它们是 FACTORY 范围、
-- 已绑定执行器 (camera_subscribe / camera_unsubscribe / scale_calibrate / scale_troubleshoot /
-- trace_code_format), 是客户可见的真实功能, 不是设备内部调试项。
-- 摄像头订阅/取消属写操作, 例句只负责让它们进候选, 是否执行仍由决策层 + 确认 + 权限
-- (system:read_write, equipment:read_write) 把关, 本迁移不改权限。
--
-- 幂等: (intent_code, example_text) 唯一约束 + ON CONFLICT DO NOTHING。
-- 表由 V20261101_51 建立 (纯 Python 读写, Java 无实体, JPA validate 不涉及)。

INSERT INTO ai_intent_examples (intent_code, example_text, source) VALUES
    ('CAMERA_SUBSCRIBE', '帮我订阅一下车间摄像头的告警', 'MIGRATION_1204'),
    ('CAMERA_SUBSCRIBE', '二号库房的摄像头有事件的时候通知我', 'MIGRATION_1204'),
    ('CAMERA_SUBSCRIBE', '我想收到仓库摄像头的报警推送', 'MIGRATION_1204'),
    ('CAMERA_SUBSCRIBE', '订阅摄像头事件', 'MIGRATION_1204'),

    ('CAMERA_UNSUBSCRIBE', '摄像头告警别再给我推了', 'MIGRATION_1204'),
    ('CAMERA_UNSUBSCRIBE', '取消订阅车间摄像头的事件通知', 'MIGRATION_1204'),
    ('CAMERA_UNSUBSCRIBE', '不想再收仓库摄像头的报警了', 'MIGRATION_1204'),
    ('CAMERA_UNSUBSCRIBE', '退订摄像头推送', 'MIGRATION_1204'),

    ('SCALE_CALIBRATE', '电子秤该校准了', 'MIGRATION_1204'),
    ('SCALE_CALIBRATE', '包装线那台秤称出来不准，帮我校准一下', 'MIGRATION_1204'),
    ('SCALE_CALIBRATE', '怎么给电子秤做校准', 'MIGRATION_1204'),
    ('SCALE_CALIBRATE', '秤要标定，用砝码校一下', 'MIGRATION_1204'),

    ('SCALE_TROUBLESHOOT', '电子秤连不上了怎么办', 'MIGRATION_1204'),
    ('SCALE_TROUBLESHOOT', '秤的读数一直跳，帮我排查一下', 'MIGRATION_1204'),
    ('SCALE_TROUBLESHOOT', '称重屏幕不亮，是不是秤坏了', 'MIGRATION_1204'),
    ('SCALE_TROUBLESHOOT', '电子秤没有数据传过来', 'MIGRATION_1204'),

    ('TRACE_CODE_FORMAT', '溯源码是什么格式的', 'MIGRATION_1204'),
    ('TRACE_CODE_FORMAT', '我们的追溯码一共有几位，怎么编的', 'MIGRATION_1204'),
    ('TRACE_CODE_FORMAT', '批次溯源码的编码规则是什么', 'MIGRATION_1204'),
    ('TRACE_CODE_FORMAT', '扫出来的溯源码长什么样', 'MIGRATION_1204')
ON CONFLICT (intent_code, example_text) DO NOTHING;
