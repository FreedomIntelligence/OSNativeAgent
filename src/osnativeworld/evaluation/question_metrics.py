"""Question items and tool invocations are separate units of measurement."""
from __future__ import annotations

import json
from collections.abc import Mapping


def question_call_metrics(calls):
    call_count = covered_calls = known_questions = 0
    for call in calls:
        if call.get('name') != 'ask_user_question':
            continue
        call_count += 1
        arguments = call.get('arguments')
        if isinstance(arguments, str):
            try:
                arguments = json.loads(arguments)
            except json.JSONDecodeError:
                arguments = None
        questions = arguments.get('questions') if isinstance(arguments, Mapping) else None
        if isinstance(questions, list) and questions:
            covered_calls += 1
            known_questions += len(questions)
    complete = covered_calls == call_count
    return {'question_count': known_questions if complete else None,
            'ask_user_count': known_questions if complete else None,
            'known_ask_user_count': known_questions,
            'ask_user_call_count': call_count,
            'ask_user_count_complete': complete,
            'ask_user_count_unit': 'individual_question',
            'ask_user_count_source': 'ask_user_question_tool_arguments',
            'question_count_unit': 'individual_question',
            'question_count_source': 'ask_user_question_tool_arguments'}
