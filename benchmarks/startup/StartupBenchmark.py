#!/usr/bin/env python3
"""Standard Python subprocess startup benchmark for standalone or TruffleShell runs."""

import math
import subprocess
import sys
import time

USAGE = "Usage: StartupBenchmark.py [standalone|managed] [iterations]"
WORKLOAD = "print('STARTUP_CHILD_OK')"
EXPECTED_OUTPUT = b"STARTUP_CHILD_OK"


def parse_args(argv):
    if len(argv) == 1 and argv[0] in ("-h", "--help"):
        print(USAGE)
        sys.exit(0)
    mode = "auto"
    index = 0
    if argv and argv[0] in ("standalone", "managed"):
        mode = argv[0]
        index += 1
    if len(argv) > index + 1:
        sys.stderr.write(USAGE + "\n")
        sys.exit(2)
    iterations = 30
    if len(argv) > index:
        try:
            iterations = int(argv[index])
        except ValueError:
            sys.stderr.write("Iterations must be a positive integer.\n" + USAGE + "\n")
            sys.exit(2)
    if iterations <= 0:
        sys.stderr.write("Iterations must be a positive integer.\n")
        sys.exit(2)
    return mode, iterations


def percentile(ordered, pct):
    if len(ordered) == 1:
        return ordered[0]
    rank = (pct / 100.0) * (len(ordered) - 1)
    low = math.floor(rank)
    high = math.ceil(rank)
    if low == high:
        return ordered[low]
    return ordered[low] + (ordered[high] - ordered[low]) * (rank - low)


def sample(executable):
    started = time.perf_counter_ns()
    proc = subprocess.Popen(
        [executable, "-c", WORKLOAD],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
    )
    try:
        if proc.stdin is not None:
            proc.stdin.close()
        output = proc.stdout.read() if proc.stdout is not None else b""
        if proc.stdout is not None:
            proc.stdout.close()
        status = proc.wait()
        if status != 0:
            raise RuntimeError(
                f"Child exited with status {status}: {output.decode('utf-8', errors='replace')}"
            )
        if output.strip() != EXPECTED_OUTPUT:
            raise RuntimeError(f"Unexpected child output: {output!r}")
    except BaseException:
        try:
            if proc.poll() is None:
                proc.kill()
                proc.wait()
        finally:
            if proc.stdin is not None and not proc.stdin.closed:
                proc.stdin.close()
            if proc.stdout is not None and not proc.stdout.closed:
                proc.stdout.close()
        raise
    return (time.perf_counter_ns() - started) / 1_000_000.0


def main():
    mode, iterations = parse_args(sys.argv[1:])
    executable = sys.executable
    if not executable:
        sys.stderr.write("sys.executable is empty; cannot launch Python subprocesses.\n")
        sys.exit(2)

    print(f"Python subprocess startup benchmark ({mode}, {iterations} samples)")
    print(f"Implementation: {sys.implementation.name}")
    print(f"Python: {sys.version}")
    print(f"Executable: {executable}")
    print(f"Workload: {WORKLOAD}")
    print("Scope: subprocess launch through stream closure and confirmed termination.")
    print("Parent startup is excluded. The first sample may include cold runtime work.")

    samples = []
    for index in range(iterations):
        elapsed = sample(executable)
        samples.append(elapsed)
        number = index + 1
        if number <= 5 or number % 10 == 0 or number == iterations:
            print(f"  [subprocess] #{number}/{iterations}: {elapsed:.3f} ms", flush=True)

    ordered = sorted(samples)
    total = sum(samples)
    mean = total / len(samples)
    print(f"  Total: {total:.3f} ms; first: {samples[0]:.3f} ms; mean: {mean:.3f} ms")
    if len(samples) > 5:
        warm = sum(samples[5:]) / (len(samples) - 5)
        print(f"  Mean excluding first five: {warm:.3f} ms")
    print(
        "  Min / P50 / P95 / Max: "
        f"{ordered[0]:.3f} / {percentile(ordered, 50):.3f} / "
        f"{percentile(ordered, 95):.3f} / {ordered[-1]:.3f} ms"
    )
    print(f"BENCHMARK_COMPLETE mode={mode} samples={len(samples)}")


if __name__ == "__main__":
    main()
