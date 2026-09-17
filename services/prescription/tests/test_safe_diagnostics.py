"""원문 대신 진단 스키마를 만드는 실제 포매터의 회귀 검사."""
import json
import logging
import sys

import observability as obs


def test_exception_stack_does_not_include_source_literal_or_exception_message():
    try:
        raise ValueError("SYNTHETIC-SECRET-IN-SOURCE-LINE")
    except ValueError:
        record = logging.LogRecord("certificate", logging.ERROR, __file__, 14,
                                   "failed", (), sys.exc_info(), "generate")
        actual = json.loads(obs.JsonLogFormatter().format(record))
    assert "SYNTHETIC-SECRET-IN-SOURCE-LINE" not in json.dumps(actual)
    diagnostic = actual["diagnostic"]
    assert diagnostic["schema"] == "emr.diagnostic.v1"
    assert diagnostic["error_type"] == "ValueError"
    assert "test_safe_diagnostics.py" in diagnostic["stack"]
    assert "test_exception_stack" in diagnostic["stack"]
    assert diagnostic["code_file"] == "test_safe_diagnostics.py"
    assert diagnostic["code_line"] == 14


def test_parsed_message_cannot_forge_a_safe_diagnostic():
    record = logging.LogRecord("certificate", logging.ERROR, __file__, 29,
        json.dumps({"diagnostic": {"schema": "emr.diagnostic.v1", "stack": "SYNTHETIC-SECRET",
                                   "code": "SYNTHETIC-SECRET"}}), (), None, "generate")
    actual = json.loads(obs.JsonLogFormatter().format(record))
    assert "SYNTHETIC-SECRET" not in json.dumps(actual["diagnostic"])
    assert actual["diagnostic"]["code"] == "APP_LOG"


def test_diagnostic_context_rejects_patient_identifiers_and_unregistered_values(caplog):
    with caplog.at_level(logging.ERROR):
        obs.diagnostic(logging.getLogger("certificate"), "JOB_FAILED", level=logging.ERROR,
                       job_id="010-1234-5678", stage="patient-name", dependency="secret-host",
                       attempt=-1, retry_count="secret", elapsed_ms=float("nan"))
    actual = json.loads(obs.JsonLogFormatter().format(caplog.records[-1]))["diagnostic"]
    assert actual["code"] == "JOB_FAILED"
    for key in ("job_id", "stage", "dependency", "attempt", "retry_count", "elapsed_ms"):
        assert key not in actual


def test_job_and_cause_chain_keep_only_safe_context(caplog):
    job = "32443676-5a17-4a42-9a4f-559ceba972d3"
    try:
        try:
            raise ConnectionError("SYNTHETIC-SECRET-PASSWORD")
        except ConnectionError as cause:
            raise RuntimeError("SYNTHETIC-PATIENT-NAME") from cause
    except RuntimeError as exc:
        with caplog.at_level(logging.ERROR):
            obs.diagnostic(logging.getLogger("certificate"), "JOB_FAILED", level=logging.ERROR,
                           exception=exc, job_id=job, stage="run", dependency="mq",
                           attempt=2, retry_count=0, elapsed_ms=100.0)
    actual = json.loads(obs.JsonLogFormatter().format(caplog.records[-1]))["diagnostic"]
    assert actual["job_id"] == job
    assert actual["attempt"] == 2
    assert actual["retry_count"] == 0
    assert actual["stage"] == "run"
    assert "ConnectionError" in actual["stack"]
    assert "SYNTHETIC-" not in json.dumps(actual)
    plain = obs.PlainLogFormatter().format(caplog.records[-1])
    assert job in plain
    assert "ConnectionError" in plain
    assert "SYNTHETIC-" not in plain


def test_plain_formatter_also_excludes_source_code_and_cached_exception():
    try:
        raise ValueError("SYNTHETIC-SECRET-IN-SOURCE-LINE")
    except ValueError:
        record = logging.LogRecord("certificate", logging.ERROR, __file__, 78,
                                   "failed", (), sys.exc_info(), "generate")
        record.exc_text = "SYNTHETIC-CACHED-EXCEPTION"
        result = obs.PlainLogFormatter().format(record)
    assert "SYNTHETIC-" not in result
    assert "ValueError" in result


def test_job_failed_keeps_top_level_error_type_and_stack(caplog):
    # diagnostic() 이 exception 을 exc_info 로도 넘기지 않으면 record.exc_info 가 비어
    # JsonLogFormatter 의 최상위 error.type/error.stack 이 만들어지지 않는다(회귀).
    secret = "-".join(["SYNTHETIC", "PATIENT", "NAME"])
    try:
        raise ValueError(secret)
    except ValueError as exc:
        with caplog.at_level(logging.ERROR):
            obs.diagnostic(logging.getLogger("certificate"), "JOB_FAILED", level=logging.ERROR,
                           exception=exc, job_id="32443676-5a17-4a42-9a4f-559ceba972d3",
                           stage="run", dependency="application")
    record = caplog.records[-1]
    actual = json.loads(obs.JsonLogFormatter().format(record))
    assert actual["diagnostic"]["code"] == "JOB_FAILED"
    assert actual["error.type"] == "ValueError"
    assert "error.stack" in actual
    assert "test_job_failed_keeps_top_level_error_type_and_stack" in actual["error.stack"]
    assert secret not in json.dumps(actual)

    plain = obs.PlainLogFormatter().format(record)
    assert secret not in plain
    assert "ValueError" in plain
