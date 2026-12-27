"""
Server-side structural and consistency verifier for Skull Flow 2.3.10 Alpha ЦДЗ results.

Verifies that proposed AI answers satisfy the exact contract of the target question type,
match the real provided options/columns/slots, contain zero internal contradictions, and
never treat prose-only explanations as completed structured answers.
Never claims guaranteed correctness merely because a model rechecked an answer, and never
submits graded assignments to МЭШ.
"""

from __future__ import annotations

import math
import re
from typing import Any


_NUMBER_RE = re.compile(r"^[+-]?\d+(?:[.,]\d+)?$")


def _clean_str(val: Any) -> str:
    return str(val).strip() if val is not None else ""


def _parse_number(raw: str) -> float | None:
    cleaned = (
        raw.strip()
        .replace("\u00a0", "")
        .replace(" ", "")
        .replace("−", "-")
        .replace("–", "-")
        .replace(",", ".")
    )
    if not cleaned:
        return None
    try:
        num = float(cleaned)
    except ValueError:
        return None
    return num if math.isfinite(num) else None


def verify_cdz_answer_payload(body: dict[str, Any]) -> dict[str, Any]:
    """
    Validates a single structured ЦДЗ question + proposed answer + optional recheck metadata.
    Returns clean Russian user-facing issues with zero internal technical jargon.
    """
    question = body.get("question")
    if not isinstance(question, dict):
        return {
            "ok": False,
            "status": "FAILED",
            "formatValid": False,
            "needsReview": True,
            "guaranteedCorrect": False,
            "issues": ["Данные задания переданы не полностью."],
            "summary": "Повторите загрузку вопроса и попробуйте снова.",
            "stages": ["INPUT_CHECK_FAILED"],
        }

    q_type = _clean_str(question.get("type")).upper()
    answer = body.get("answer")
    if not isinstance(answer, dict):
        answer = {}
    answer_kind = _clean_str(answer.get("kind")).lower()
    explanation = _clean_str(body.get("explanation"))
    ambiguous = bool(body.get("ambiguous", False))
    uncertainty_reason = _clean_str(body.get("uncertaintyReason"))
    recheck_agrees = body.get("recheckAgrees")  # True / False / None
    recheck_issue = _clean_str(body.get("recheckIssue"))

    stages = ["RECEIVED", "INPUT_COMPLETENESS_CHECK", "STRUCTURE_CHECK"]
    issues: list[str] = []
    format_valid = True

    if not answer_kind or answer_kind == "empty":
        format_valid = False
        if explanation:
            issues.append("Получено только объяснение без готового ответа в нужном формате.")
        else:
            issues.append("Ответ для этого вопроса не сформирован.")
    elif q_type == "SINGLE_CHOICE":
        valid_ids = {_clean_str(o.get("id")) for o in (question.get("options") or []) if isinstance(o, dict) and _clean_str(o.get("id"))}
        if not valid_ids:
            format_valid = False
            issues.append("Варианты ответа не загружены.")
        else:
            opt_id = _clean_str(answer.get("optionId"))
            if answer_kind != "single" or not opt_id or opt_id not in valid_ids:
                format_valid = False
                issues.append("Выбранный вариант отсутствует среди доступных вариантов задания.")
    elif q_type == "MULTI_CHOICE":
        valid_ids = {_clean_str(o.get("id")) for o in (question.get("options") or []) if isinstance(o, dict) and _clean_str(o.get("id"))}
        raw_ids = [_clean_str(x) for x in (answer.get("optionIds") or []) if _clean_str(x)]
        if not valid_ids:
            format_valid = False
            issues.append("Варианты ответа не загружены.")
        elif answer_kind != "multi" or not raw_ids:
            format_valid = False
            issues.append("Нужно выбрать хотя бы один доступный вариант ответа.")
        elif any(i not in valid_ids for i in raw_ids):
            format_valid = False
            issues.append("Один из выбранных вариантов отсутствует в задании.")
    elif q_type == "MATCHING":
        left_ids = {_clean_str(o.get("id")) for o in (question.get("matchingSources") or []) if isinstance(o, dict) and _clean_str(o.get("id"))}
        right_ids = {_clean_str(o.get("id")) for o in (question.get("matchingTargets") or []) if isinstance(o, dict) and _clean_str(o.get("id"))}
        pairs = answer.get("pairs") if isinstance(answer.get("pairs"), dict) else {}
        if not left_ids or not right_ids:
            format_valid = False
            issues.append("Колонки задания загружены не полностью.")
        elif answer_kind != "matching" or not pairs:
            format_valid = False
            issues.append("Получено объяснение без заполненных пар соответствия.")
        else:
            clean_pairs = {_clean_str(k): _clean_str(v) for k, v in pairs.items() if _clean_str(k) and _clean_str(v)}
            if len(clean_pairs) != len(left_ids):
                format_valid = False
                issues.append(f"Сопоставлены не все пары ({len(clean_pairs)} из {len(left_ids)}).")
            elif any(k not in left_ids or v not in right_ids for k, v in clean_pairs.items()):
                format_valid = False
                issues.append("Часть выбранных соответствий отсутствует среди вариантов задания.")
    elif q_type == "ORDERING":
        order_groups = [g for g in (question.get("orderGroups") or []) if isinstance(g, dict)]
        if order_groups:
            grouped = answer.get("groupedOrderedIds") if isinstance(answer.get("groupedOrderedIds"), dict) else {}
            if answer_kind != "order_multiple" or not grouped:
                format_valid = False
                issues.append("Не указан порядок элементов для цепочек.")
            else:
                for grp in order_groups:
                    gid = _clean_str(grp.get("groupId"))
                    expected = [_clean_str(i.get("id")) for i in (grp.get("items") or []) if isinstance(i, dict) and _clean_str(i.get("id"))]
                    got = [_clean_str(x) for x in (grouped.get(gid) or []) if _clean_str(x)]
                    if len(got) != len(expected) or set(got) != set(expected):
                        format_valid = False
                        issues.append("Последовательность должна включать каждый элемент ровно один раз.")
                        break
        else:
            expected = [_clean_str(i.get("id")) for i in (question.get("orderingItems") or []) if isinstance(i, dict) and _clean_str(i.get("id"))]
            got = [_clean_str(x) for x in (answer.get("orderedIds") or []) if _clean_str(x)]
            if not expected:
                format_valid = False
                issues.append("Элементы последовательности не загружены.")
            elif answer_kind != "ordering" or len(got) != len(expected) or set(got) != set(expected):
                format_valid = False
                issues.append("Последовательность должна включать каждый элемент ровно один раз.")
    elif q_type == "GROUPS":
        valid_items = {_clean_str(o.get("id")) for o in (question.get("options") or []) if isinstance(o, dict) and _clean_str(o.get("id"))}
        valid_groups = {_clean_str(g.get("id")) for g in (question.get("groupHeaders") or []) if isinstance(g, dict) and _clean_str(g.get("id"))}
        assignments = answer.get("assignments") if isinstance(answer.get("assignments"), dict) else {}
        assigned = [_clean_str(x) for vals in assignments.values() if isinstance(vals, list) for x in vals if _clean_str(x)]
        if answer_kind != "groups" or not assigned:
            format_valid = False
            issues.append("Не выполнено распределение элементов по группам.")
        elif any(x not in valid_items for x in assigned) or (valid_groups and any(_clean_str(k) not in valid_groups for k in assignments)):
            format_valid = False
            issues.append("В распределении встречаются отсутствующие элементы или группы.")
    elif q_type in ("INLINE_CHOICE", "FILL_BLANKS"):
        slots = [s for s in (question.get("blankSlots") or []) if isinstance(s, dict) and _clean_str(s.get("id"))]
        vals = answer.get("values") if isinstance(answer.get("values"), dict) else {}
        if not slots:
            format_valid = False
            issues.append("Пропуски задания не загружены.")
        elif answer_kind != "blanks" or not vals:
            format_valid = False
            issues.append("Пропуски в задании не заполнены.")
        else:
            for slot in slots:
                sid = _clean_str(slot.get("id"))
                val = _clean_str(vals.get(sid))
                if not val:
                    format_valid = False
                    issues.append("Заполнены не все пропуски задания.")
                    break
                choice_ids = {_clean_str(x) for x in (slot.get("choiceIds") or []) if _clean_str(x)}
                choices = {_clean_str(x) for x in (slot.get("choices") or []) if _clean_str(x)}
                if choice_ids and val not in choice_ids and val not in choices:
                    format_valid = False
                    issues.append("Выбранный вариант пропуска отсутствует среди доступных.")
                    break
    elif q_type == "NUMERIC_INPUT":
        raw_val = _clean_str(answer.get("rawValue"))
        if answer_kind != "numeric" or _parse_number(raw_val) is None:
            format_valid = False
            issues.append("Ожидается корректный числовой ответ.")
    elif q_type == "MATH_EXPRESSION":
        expr = _clean_str(answer.get("expression"))
        if answer_kind != "math" or not expr or len(expr) > 200:
            format_valid = False
            issues.append("Ожидается математическое выражение.")
    elif q_type == "TEXT_INPUT":
        txt = _clean_str(answer.get("value"))
        if answer_kind != "text" or not txt:
            format_valid = False
            issues.append("Ожидается текстовый ответ.")
    elif q_type == "TABLE_INPUT":
        vals = answer.get("values") if isinstance(answer.get("values"), dict) else {}
        if answer_kind != "table_cells" or not any(_clean_str(v) for v in vals.values()):
            format_valid = False
            issues.append("Ячейки таблицы не заполнены.")
    elif q_type == "GRID_INPUT":
        vals = answer.get("values") if isinstance(answer.get("values"), dict) else {}
        if answer_kind != "grid_cells" or not vals:
            format_valid = False
            issues.append("Ячейки сетки не заполнены.")
    elif q_type == "UNSUPPORTED":
        format_valid = False
        issues.append("Этот формат задания требует ручного выполнения.")

    stages.append("CONSISTENCY_CHECK")
    needs_review = False
    if ambiguous:
        needs_review = True
        issues.append(uncertainty_reason or "Условие задания неоднозначно или не хватает данных.")
    if recheck_agrees is False:
        needs_review = True
        issues.append(recheck_issue or "Дополнительная проверка выявила возможное расхождение.")
    elif recheck_agrees is None and format_valid:
        needs_review = True
        issues.append("Дополнительная проверка не подтвердила ответ — просмотрите вручную.")

    stages.append("READY_FOR_USER")
    if not format_valid:
        status = "FAILED"
        needs_review = True
    elif needs_review:
        status = "NEEDS_REVIEW"
    else:
        status = "COMPLETED"

    summary = (
        "Структура и согласованность ответа проверены. Перед отправкой обязательно просмотрите результат."
        if status == "COMPLETED"
        else issues[0]
        if issues
        else "Требуется проверка пользователем."
    )
    return {
        "ok": True,
        "status": status,
        "formatValid": format_valid,
        "needsReview": needs_review,
        "guaranteedCorrect": False,
        "issues": issues,
        "summary": summary,
        "stages": stages,
    }
