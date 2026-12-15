import shutil
import subprocess
from pathlib import Path

import pytest

JAVA_SRC = Path(__file__).parents[1] / "twr" / "TryWithResources.java"
has_jdk = shutil.which("javac") is not None and shutil.which("java") is not None


@pytest.fixture(scope="module")
def classes(tmp_path_factory):
    if not has_jdk:
        pytest.skip("no JDK on PATH")
    out = tmp_path_factory.mktemp("twr")
    subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(out), str(JAVA_SRC)], check=True)
    return out


@pytest.fixture(scope="module")
def lines(classes):
    run = subprocess.run(
        ["java", "-ea", "-cp", str(classes), "TryWithResources"],
        capture_output=True,
        text=True,
        encoding="utf-8",
    )
    assert run.returncode == 0, run.stderr
    return run.stdout.splitlines()


def line(lines, prefix):
    return next(x for x in lines if x.startswith(prefix))


def test_all_claims_confirmed(lines):
    assert lines[-1] == "all try-with-resources claims confirmed"


def test_close_runs_before_catch(lines):
    assert line(lines, "1 order").split(": ", 1)[1].split(" -> ") == [
        "open a",
        "body throws",
        "close a",
        "catch sees closed=true",
        "finally",
    ]


def test_resources_close_in_reverse_order(lines):
    events = line(lines, "2 reverse close").split(": ", 1)[1].split(" -> ")
    assert events[-3:] == ["close rows", "close stmt", "close conn"]


def test_close_failure_is_suppressed_not_lost(lines):
    assert "primary='query failed', suppressed='close failed: conn'" in line(
        lines, "3 suppressed"
    )
    assert "'query failed' is lost" in line(lines, "3 old try/finally")


def test_outer_catch_response_never_reaches_the_client(lines):
    assert line(lines, "4 broken") == "4 broken: client received '', 500 lost: socket closed"
    assert "client received '500 internal error'" in line(lines, "4 fixed")


def test_content_length_counts_bytes(lines):
    assert line(lines, "5 content-length") == "5 content-length: 20 chars but 22 bytes"


def test_refuses_to_run_without_ea(classes):
    run = subprocess.run(
        ["java", "-cp", str(classes), "TryWithResources"], capture_output=True, text=True
    )
    assert run.returncode != 0
    assert "java -ea" in run.stderr
