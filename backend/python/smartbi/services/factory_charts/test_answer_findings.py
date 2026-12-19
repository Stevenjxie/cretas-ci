from .conversation import render_answer


def test_multi_chart_answer_groups_findings_without_losing_their_metric():
    selected = [
        {'id': 'defects', 'metric': '不良数量', 'findings': {'attention': ['最高 12 kg', '最低 2 kg']}},
        {'id': 'inspections', 'metric': '检验批次', 'findings': {
            'attention': ['最高 9 批'], 'suggestions': ['核对检验记录'],
        }},
    ]
    facts = [
        {'candidateId': 'defects', 'label': '合计', 'value': 14, 'unit': 'kg'},
        {'candidateId': 'inspections', 'label': '合计', 'value': 9, 'unit': '批'},
    ]

    answer = render_answer('看质量', selected, facts, ['仅含已检验批次'])

    assert answer.startswith('不良数量合计为14kg；检验批次合计为9批。')
    assert answer.count('需关注：') == 1
    assert '需关注：不良数量：最高 12 kg；不良数量：最低 2 kg；检验批次：最高 9 批' in answer
    assert '\n建议：检验批次：核对检验记录' in answer
    assert '\n限制：仅含已检验批次' in answer

    single = render_answer('看质量', selected[:1], facts[:1], [])
    assert single == '不良数量合计为14kg。\n分析：需关注：最高 12 kg；最低 2 kg'
    assert single.count('需关注：') == 1

    selected[0]['findings'].update(good=['稳定', '达标'], suggestions=['复核', '记录'])
    assert render_answer('看质量', selected[:1], facts[:1], []) == (
        '不良数量合计为14kg。\n分析：做得好：稳定；达标；需关注：最高 12 kg；最低 2 kg；建议：复核；记录'
    )
