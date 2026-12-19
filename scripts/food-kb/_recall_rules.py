"""Shared regulatory text for food recall knowledge-base documents."""

RECALL_SOURCE = "《食品召回管理办法》（国家市场监督管理总局令第122号，2026-12-01起施行）"

_VERSION = f"""【适用版本】{RECALL_SOURCE}。适用日期早于2026-12-01时，请查阅2015年第12号令（施行至 2026-11-30）；该令自2026-12-01起废止（第四十二条）。"""

RECALL_LEGACY = """【旧版第12号令（施行至 2026-11-30），第十三条、第十八条】旧版已自2026-12-01起废止。食品生产者知悉风险后，一级24小时、二级48小时、三级72小时内启动召回；自公告发布之日起，一级10个工作日、二级20个工作日、三级30个工作日内完成。情况复杂的，经主管部门同意可适当延长并公布。原文：https://www.samr.gov.cn/zw/zfxxgk/fdzdgknr/fgs/art/2023/art_26562ccb58894994a26544bb2c40930d.html"""

_GRADES_AND_DEADLINES = """【第九条：召回分级】按食品安全风险的严重程度和紧急程度分为三级。需要控制食品安全风险时：
- 一级召回：食品可能导致急性中毒、亚急性中毒、严重健康损害或死亡。
- 二级召回：食品可能导致慢性中毒或一般健康损害。
- 三级召回：食品存在其他不符合食品安全标准的情形。

【第十一条：完成召回启动】食品生产经营者应自发现食品安全风险起，按级别在以下时限内完成第十条规定的各项启动工作：一级24小时、二级36小时、三级48小时。
【第十五条：完成召回】自报送召回计划之日起，一级10日内、二级20日内、三级30日内完成。情况复杂的，经市场监督管理部门同意，可适当延长并公布。"""

RECALL_GRADES_AND_DEADLINES = "\n\n".join((_VERSION, RECALL_LEGACY, _GRADES_AND_DEADLINES))

RECALL_STARTUP_STEPS = """【第十条：召回启动工作】确定等级、制定召回计划、通知相关生产经营者、向社会发布公告，并向第五条第三款规定的市场监督管理部门报告召回计划。公告应通过企业网站、相关媒体等可触达相关公众的渠道发布。确认食品未销售至消费者且通过召回通知即可实施召回时，可免于发布社会公告。"""

# Keep the announcement duty and exception together in the first 600 characters
# after ingestion normalizes whitespace. Append RECALL_LEGACY after the local text.
RECALL_CURRENT = "\n\n".join((_VERSION, _GRADES_AND_DEADLINES, RECALL_STARTUP_STEPS))

RECALL_HANDLING = """【第二十一条：召回食品处理】采取无害化处理、销毁等措施防止食品再次流入市场；无害化处理或销毁前向所在地县级市场监督管理部门报告。因标签、标志或说明书不符合食品安全标准被召回的食品，生产者采取补救措施且能保证安全时可继续销售，销售时须向消费者明示补救措施。"""
