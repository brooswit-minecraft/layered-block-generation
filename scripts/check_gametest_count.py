#!/usr/bin/env python3
"""Fail closed on a GameTest server run that silently did nothing.

Gradle reports BUILD SUCCESSFUL even when the GameTest server fails to start
or ran zero tests, so a green `./gradlew runGameTestServer` exit code alone
proves nothing. This checks the run's own log for unambiguous evidence: the
server must not have failed to start, there must be no reported
required-test failures, and the completed/passed counts must both exactly
equal the number of acceptance tests this mod declares (MINECRAFT-500).

Live NeoForge GameTestServer log format (confirmed by an actual CI run, not
assumed): passing tests are only ever counted, never individually named --
"Running test batch 'defaultBatch:0' (3 tests)..." -- so a per-test-name
substring check (as Courier Craft's MINECRAFT-493 guard does, whose overall
pattern this is adapted from) cannot work here; only a failing test gets an
explicit "<lowercased name> failed at ..." line. Matching the exact expected
count is the strongest check this log format actually supports.
"""
import re
import sys
from pathlib import Path


class RuntimeEvidenceError(ValueError):
    """The GameTest log cannot prove a complete, non-trivial run."""


EXPECTED_REQUIRED_TEST_COUNT = 21  # GentleSlopeGameTests adds seven, StreamEdgeGameTests four; includes podzolAndMossyBouldersSmoothOnOpenGround and builtMossyCobblestoneStaysWhole
# MINECRAFT-619 dropped a third test, smoothSurfaceFeatureIsRegistered: this mod no longer
# registers a worldgen Feature at all (worldgen smoothing now runs from a runtime chunk-load
# hook instead, so it reaches untagged custom/private-dimension biomes too), so there is nothing
# left for that test to assert about a registered Feature.
# MINECRAFT-630 review added two more in this same existing suite (not a new boot suite):
# loadedChunkOrNullNeverForcesAChunkToLoad and loadedChunkOrNullResolvesAnAlreadyLoadedChunkToTheRealOne,
# the production-path regression for the no-load-path chunk-read fix.
# MINECRAFT-630 live-QA follow-up added deepBorderFloorWaitsForItsNeighbourThenWritesOnce.
# MINECRAFT-630 review (comment 58419): the generation-FULL-vs-ticket-FULL gap's own regression
# (NonBlockingRead.isReadyNonBlocking) deliberately stayed a FAST test, not a GameTest -- the count
# stayed at 4 through that round, per that review's own instruction.
# MINECRAFT-630 review (comment 58503/58504/58510) added two more, still in this same suite:
# deferredGrassConversionPreservesARealReplacementInstead and
# deferredSnowConversionPreservesARealReplacementInstead, the explicitly requested production-path
# regression (real BlockStates, real ChunkSmoothing.stepSurfaceColumn) for the deferred-conversion
# source-state revalidation fix -- the generic string-based ColumnSweepTest alone wasn't enough.


def verify_runtime_log(log_text):
    if re.search(r"Failed to start the minecraft server", log_text, re.I):
        raise RuntimeEvidenceError("GameTest server startup failed")
    if re.search(r"\b\d+\s+required tests failed\b", log_text):
        raise RuntimeEvidenceError("required GameTest failure evidence")
    completed = list(re.finditer(r"=+\s*(\d+)\s+GAME TESTS COMPLETE\s+IN\s+", log_text))
    passed = list(re.finditer(r"All\s+(\d+)\s+required tests passed", log_text))
    if len(completed) != 1 or len(passed) != 1:
        raise RuntimeEvidenceError("missing or ambiguous completion/pass summary")
    if completed[0].end() > passed[0].start() or completed[0].group(1) != passed[0].group(1):
        raise RuntimeEvidenceError("completion/pass summaries are not one consistent terminal pair")
    count = int(completed[0].group(1))
    if count != EXPECTED_REQUIRED_TEST_COUNT:
        raise RuntimeEvidenceError(
            f"expected exactly {EXPECTED_REQUIRED_TEST_COUNT} required GameTests to complete and pass, got {count}")
    return count


def main(argv):
    if len(argv) != 2:
        raise SystemExit(f"usage: {argv[0]} <gametest.log>")
    try:
        passed = verify_runtime_log(Path(argv[1]).read_text())
    except (OSError, RuntimeEvidenceError) as error:
        raise SystemExit(f"GameTest count guard failed: {error}") from error
    print(f"GameTest count guard passed: {passed} required coinstalled-runtime cases")


if __name__ == "__main__":
    main(sys.argv)
