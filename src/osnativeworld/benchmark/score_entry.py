"""Execution reports carry evidence, never legacy checkpoint scores."""


def unscored_execution(total):
    return {
        'scoring': {
            'status': 'not_scored',
            'protocol': 'outcome-rules-v1',
            'entrypoint': 'scripts/score_scenario.py',
            'total': total,
        },
        'score_admission': {
            'admitted': False,
            'basis': 'execution_evidence_only',
            'reason': 'offline_scoring_required',
        },
    }
