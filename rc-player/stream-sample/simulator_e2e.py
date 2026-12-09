"""Plays rc-player-stream-sample end to end in android-simulator (github.com/yschimke/android-simulator).

The player (the default process) follows the creator (`:creator`) over the binder. The run checks
that the first version arrives whole, and that each tap on the document goes to the creator as an
event and comes back as a changeset, never as another whole document. It saves a screenshot after
each stage and the player's log under `--out`.

    ./gradlew :rc-player-stream-sample:assembleDebug
    python3 rc-player/stream-sample/simulator_e2e.py \
        --client <android-simulator>/clients/python \
        --cli <android-simulator>/simulator/cli/build/install/android-simulator/bin/android-simulator \
        --java <JDK 21>

Standard library only, besides the simulator's Python client (`--client`, or installed).
"""

import argparse
import json
import os
import re
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
parser = argparse.ArgumentParser()
parser.add_argument(
    "--apk", default=os.path.join(HERE, "build/outputs/apk/debug/rc-player-stream-sample-debug.apk")
)
parser.add_argument("--cli", help="the android-simulator launcher (default: $SIM_CLI or PATH)")
parser.add_argument("--client", help="android-simulator's clients/python, if not installed")
parser.add_argument("--java", help="a JDK 21+, if the default java is older")
parser.add_argument("--out", default=os.path.join(HERE, "build/simulator"))
options = parser.parse_args()
if options.client:
    sys.path.insert(0, options.client)
from android_simulator import Simulator  # noqa: E402

COUNTS = re.compile(r"Received (\d+) document\(s\), (\d+) changeset\(s\)")


def counts(sim):
    """The player's own tally, as it shows it: (documents, changesets)."""
    for text in sim.texts():
        match = COUNTS.search(text)
        if match:
            return int(match.group(1)), int(match.group(2))
    return None


def wait_counts(sim, accept, timeout=60):
    deadline = time.time() + timeout
    while time.time() < deadline:
        shown = counts(sim)
        if shown and accept(shown):
            return shown
        sim.cmd("wait", ms=300)
    raise AssertionError(f"the player shows {counts(sim)}; the screen has {sim.texts()[:20]}")


def tap_and_wait(sim, label, then, taps):
    """Taps [label] on the document, waits for the creator's answer [then], and returns the tally."""
    before = counts(sim)
    sim.tap(label)
    sim.wait_for(then)
    sim.wait_for(f"Taps handled: {taps}")
    return wait_counts(sim, lambda shown: shown[1] > before[1])


os.makedirs(options.out, exist_ok=True)
args = ["--java", options.java] if options.java else []
with Simulator(
    [options.apk],
    cli=[options.cli] if options.cli else None,
    args=args,
    log=os.path.join(options.out, "simulator.log"),
) as sim:
    wait_counts(sim, lambda shown: shown[0] >= 1)
    sim.wait_for("Taps handled: 0")
    player = next(t for t in sim.texts() if t.startswith("Player in "))
    creator = next(t for t in sim.texts() if t.startswith("Composed in "))
    assert ":creator" in creator and ":creator" not in player, (player, creator)
    sim.wait_still()
    sim.screenshot(os.path.join(options.out, "1-first-version.png"))

    tap_and_wait(sim, "[ Add a task ]", "[ ] Task 2", taps=1)
    sim.screenshot(os.path.join(options.out, "2-task-added.png"))
    tap_and_wait(sim, "[ ] Write the stream", "[x] Write the stream", taps=2)
    for n in range(3, 6):
        tap_and_wait(sim, "[ Add a task ]", f"[ ] Task {n}", taps=n)
    shown = tap_and_wait(sim, "[ ] Task 4", "[x] Task 4", taps=6)
    sim.wait_still()
    sim.screenshot(os.path.join(options.out, "3-after-six-taps.png"))

    log = sim.cmd("logcat", op="dump", filters={"RcStreamSample": "V"}, default="S")
    with open(os.path.join(options.out, "player-log.txt"), "w") as f:
        f.write("\n".join(entry["message"] for entry in log["entries"]) + "\n")

    # One whole document, when it connected; each tap after it, one changeset.
    documents, changesets = shown
    assert documents == 1, f"{documents} whole documents"
    assert changesets >= 6, f"{changesets} changesets for six taps"
    print(f"PASS: {player}; {creator}; {documents} document, {changesets} changesets")
    print(f"evidence in {options.out}")
