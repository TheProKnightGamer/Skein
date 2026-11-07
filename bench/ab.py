#!/usr/bin/env python3
"""Compare two Skein builds on one target: interleaved legs, paired ratios.

    python3 bench/ab.py --target 1.21.1-neoforge --old bench/jars/old.jar --new <new.jar> \
        --scenarios entities,mixed,quiet --reps 3 --out bench/work/ab-<name>

run.py answers "how much faster than vanilla"; this answers "is the new build faster than the old
one". Every leg is config B (leg.py), so both builds get the same world, players and threadCount.
Within a repetition the two builds run back to back, and the order alternates between repetitions
(old,new then new,old), so load that drifts over a leg's few minutes counts against each build
equally. Each scenario is reported as the median of the per-pair ratios new/old, next to both
builds' medians and the phase lines of /skein status. --vanilla adds one config-A leg per
scenario and repetition, for the speedup over vanilla. --rival adds one leg per scenario and
repetition with another mod instead of Skein (config A plus that jar, and --rival-config files in
config/), reported against the new build.

Legs that already have a result file in --out are kept, so an interrupted comparison resumes.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
import time
from pathlib import Path

BENCH = Path(__file__).resolve().parent
sys.path.insert(0, str(BENCH))

import scenarios  # noqa: E402
from targets import TARGETS  # noqa: E402


def verdict(rs: list[dict]) -> tuple[bool, str]:
    """The checks of the legs that ran; a leg that failed to measure is counted apart, not as a failed check."""
    ran = [r for r in rs if r.get("ok")]
    ok = bool(ran) and all((r.get("checks") or {}).get("pass") for r in ran)
    failed = len(rs) - len(ran)
    return ok, ("pass" if ok else "FAIL") + (f" ({failed} leg{'s' if failed > 1 else ''} failed)" if failed else "")


def mob_counts(r: dict) -> dict[str, int] | None:
    """What a spawning leg counted afterwards, summed per category."""
    observed = (r.get("checks") or {}).get("observed")
    return {g: sum(kinds.values()) for g, kinds in observed.items()} if observed else None


def leg(args, scen: str, cfg: str, jar: Path | None, rep: int, out: Path,
        extra_mods: list[Path] = (), extra_configs: list[Path] = ()) -> dict | None:
    if out.exists():
        return json.loads(out.read_text())
    cmd = ["nice", "-n", str(args.nice), sys.executable, str(BENCH / "leg.py"), "--target", args.target,
           "--scenario", scen, "--config", "A" if jar is None else "B", "--rep", str(rep), "--out", str(out)]
    if jar is not None:
        cmd += ["--jar", str(jar)]
    if args.warmup:
        cmd += ["--warmup", str(args.warmup)]
    if args.samples:
        cmd += ["--samples", str(args.samples)]
    for e in list(args.extra_mod) + list(extra_mods):
        cmd += ["--extra-mod", str(e)]
    for c in extra_configs:
        cmd += ["--extra-config", str(c)]
    if args.cpus:
        cmd += ["--cpus", args.cpus]
    if args.skein_threads is not None:
        cmd += ["--skein-threads", str(args.skein_threads)]
    if jar is not None:
        for item in list(args.skein_set) + list(args.old_set if cfg == "old" else args.new_set if cfg == "new" else []):
            cmd += ["--skein-set", item]
    if args.max_load:
        # Other work on the box swamps a difference of a few per cent: wait for a quieter moment,
        # but not forever -- a leg that ran anyway says so in its loadavg_before.
        waited = 0
        while os.getloadavg()[0] > args.max_load and waited < args.max_wait:
            time.sleep(15)
            waited += 15
        if waited:
            print(f"  waited {waited} s for load {os.getloadavg()[0]:.1f} <= {args.max_load}", flush=True)
    print(f"[{time.strftime('%H:%M:%S')}] {scen} {cfg}", flush=True)
    subprocess.run(cmd)
    return json.loads(out.read_text()) if out.exists() else None


def phase_lines(status: str | None) -> list[str]:
    if not status:
        return []
    return [l.strip() for l in status.splitlines()
            if re.match(r"\s*(dimension overlap|random ticks|entities|block entities|minecraft:)", l)]


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--target", required=True, choices=sorted(TARGETS))
    ap.add_argument("--old", required=True, type=Path)
    ap.add_argument("--new", required=True, type=Path)
    ap.add_argument("--scenarios", default="entities,hoppers,random,mixed,quiet")
    ap.add_argument("--reps", type=int, default=3)
    ap.add_argument("--vanilla", action="store_true", help="also run config A each repetition")
    ap.add_argument("--skip-old", action="store_true", help="run no --old legs (to compare --new with --vanilla and --rival)")
    ap.add_argument("--rival", type=Path, help="another mod's jar, run instead of Skein each repetition")
    ap.add_argument("--rival-name", help="what to call it in the summary (default: the jar's name)")
    ap.add_argument("--rival-config", action="append", default=[], type=Path,
                    help="a config file for the rival, copied into config/ (repeatable)")
    ap.add_argument("--warmup", type=int)
    ap.add_argument("--samples", type=int)
    ap.add_argument("--extra-mod", action="append", default=[], type=Path)
    ap.add_argument("--nice", type=int, default=10)
    ap.add_argument("--cpus", help="run every leg's server on these CPUs only (taskset -c), like a small host")
    ap.add_argument("--skein-threads", type=int, help="Skein's threadCount in the Skein legs (default 8; 0 is its own)")
    ap.add_argument("--skein-set", action="append", default=[], metavar="SECTION.KEY=VALUE",
                    help="a Skein config value for both builds' legs (repeatable)")
    ap.add_argument("--old-set", action="append", default=[], metavar="SECTION.KEY=VALUE",
                    help="a Skein config value for the old build's legs only (repeatable); the same jar twice with "
                         "different settings compares the settings")
    ap.add_argument("--new-set", action="append", default=[], metavar="SECTION.KEY=VALUE",
                    help="the same for the new build's legs")
    ap.add_argument("--max-load", type=float, help="wait before each leg until the 1-minute load average is below this")
    ap.add_argument("--max-wait", type=int, default=1200, help="seconds to wait for --max-load (default 1200)")
    ap.add_argument("--out", required=True, type=Path)
    args = ap.parse_args()

    scens = [s for s in args.scenarios.split(",") if s]
    for s in scens:
        if s not in scenarios.SCENARIOS:
            ap.error(f"unknown scenario {s}")
    args.out.mkdir(parents=True, exist_ok=True)
    # measure frozen copies, so a rebuild during the run cannot mix builds
    jars = {}
    for name, src in (("old", args.old), ("new", args.new)):
        dst = args.out / f"{name}.jar"
        if not dst.exists():
            shutil.copy2(src, dst)
        jars[name] = dst
    rival = None
    if args.rival:
        rival = args.out / args.rival.name
        if not rival.exists():
            shutil.copy2(args.rival, rival)
        args.rival_name = args.rival_name or args.rival.stem

    legs: dict[str, dict[str, list[dict]]] = {s: {"old": [], "new": [], "vanilla": [], "rival": []} for s in scens}
    for rep in range(1, args.reps + 1):
        order = ["old", "new"] if rep % 2 else ["new", "old"]
        for s in scens:
            for name in order:
                if name == "old" and args.skip_old:
                    continue
                r = leg(args, s, name, jars[name], rep, args.out / f"{s}-{name}{rep}.json")
                if r:
                    r["rep"] = rep
                    legs[s][name].append(r)
            if args.vanilla:
                r = leg(args, s, "vanilla", None, rep, args.out / f"{s}-vanilla{rep}.json")
                if r:
                    r["rep"] = rep
                    legs[s]["vanilla"].append(r)
            if rival:
                r = leg(args, s, args.rival_name, None, rep, args.out / f"{s}-rival{rep}.json",
                        extra_mods=[rival], extra_configs=args.rival_config)
                if r:
                    r["rep"] = rep
                    legs[s]["rival"].append(r)

    summary = {}
    md = [f"# Skein A/B: {args.target}", "",
          f"- old: `{args.old.name}`, new: `{args.new.name}`; {args.reps} repetitions, order alternating"
          + (f"; server on CPUs {args.cpus}" if args.cpus else "")
          + (f"; threadCount {args.skein_threads}" if args.skein_threads is not None else "")
          + (f"; both: {', '.join(args.skein_set)}" if args.skein_set else "")
          + (f"; old: {', '.join(args.old_set)}" if args.old_set else "")
          + (f"; new: {', '.join(args.new_set)}" if args.new_set else ""),
          f"- ratio = new ms / old ms per back-to-back pair; below 1 means the new build is faster", "",
          "| scenario | old ms | new ms | median pair ratio | pair ratios | pair load (1 min) | vanilla ms | "
          "CPU ms/tick old / new / vanilla | CPU pair ratio | checks |",
          "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for s in scens:
        old = {r["rep"]: r for r in legs[s]["old"] if r.get("ok")}
        new = {r["rep"]: r for r in legs[s]["new"] if r.get("ok")}
        ratios = [round(new[k]["median_ms"] / old[k]["median_ms"], 3) for k in sorted(old) if k in new]
        loads = [max(old[k].get("loadavg_before", [0])[0], new[k].get("loadavg_before", [0])[0])
                 for k in sorted(old) if k in new]
        med = lambda rs: round(statistics.median([r["median_ms"] for r in rs]), 3) if rs else None  # noqa: E731
        cpu = lambda r: r.get("cpu_ms_per_tick", {}).get("total")  # noqa: E731
        cmed = lambda rs: (round(statistics.median([cpu(r) for r in rs]), 3)  # noqa: E731
                           if rs and all(cpu(r) for r in rs) else None)
        cpu_ratios = [round(cpu(new[k]) / cpu(old[k]), 3) for k in sorted(old)
                      if k in new and cpu(new[k]) and cpu(old[k])]
        van = [r for r in legs[s]["vanilla"] if r.get("ok")]
        checks, checks_text = verdict(legs[s]["old"] + legs[s]["new"] + legs[s]["vanilla"])
        summary[s] = {"old_ms": med(list(old.values())), "new_ms": med(list(new.values())), "pair_ratios": ratios,
                      "median_ratio": round(statistics.median(ratios), 3) if ratios else None,
                      "vanilla_ms": med(van), "checks_pass": checks, "pair_max_load": loads,
                      "old_cpu": cmed(list(old.values())), "new_cpu": cmed(list(new.values())),
                      "vanilla_cpu": cmed(van), "cpu_pair_ratios": cpu_ratios,
                      "cpu_median_ratio": round(statistics.median(cpu_ratios), 3) if cpu_ratios else None,
                      "new_cpu_groups": [r.get("cpu_ms_per_tick") for r in new.values()],
                      "old_cpu_groups": [r.get("cpu_ms_per_tick") for r in old.values()],
                      "old_phases": [phase_lines(r.get("skein_status")) for r in old.values()],
                      "new_phases": [phase_lines(r.get("skein_status")) for r in new.values()],
                      "old_mobs": [mob_counts(r) for r in old.values()],
                      "new_mobs": [mob_counts(r) for r in new.values()],
                      "vanilla_mobs": [mob_counts(r) for r in van]}
        x = summary[s]
        md.append(f"| {s} | {x['old_ms']} | {x['new_ms']} | **{x['median_ratio']}** | {x['pair_ratios']} | "
                  f"{[round(l) for l in loads]} | {x['vanilla_ms'] or '-'} | "
                  f"{x['old_cpu']} / {x['new_cpu']} / {x['vanilla_cpu'] or '-'} | {x['cpu_median_ratio']} | "
                  f"{checks_text} |")
    if rival:
        md += ["", f"### Against {args.rival_name}", "",
               f"- {args.rival_name}: `{args.rival.name}`, run with nothing else from Skein's legs installed"
               + (f" and {', '.join('`' + c.name + '`' for c in args.rival_config)} in config/" if args.rival_config else ""),
               "- ratio = new ms / rival ms per repetition; below 1 means Skein's new build is faster", "",
               f"| scenario | {args.rival_name} ms | new ms | median ratio new / rival | ratios | vanilla ms | "
               f"speedup over vanilla, {args.rival_name} / new | CPU ms/tick {args.rival_name} / new | checks "
               f"{args.rival_name} / new |",
               "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
        for s in scens:
            riv = {r["rep"]: r for r in legs[s]["rival"] if r.get("ok")}
            new = {r["rep"]: r for r in legs[s]["new"] if r.get("ok")}
            van = {r["rep"]: r for r in legs[s]["vanilla"] if r.get("ok")}
            ratios = [round(new[k]["median_ms"] / riv[k]["median_ms"], 3) for k in sorted(riv) if k in new]
            med = lambda rs: round(statistics.median([r["median_ms"] for r in rs]), 3) if rs else None  # noqa: E731
            cpu = lambda rs: (round(statistics.median([r["cpu_ms_per_tick"]["total"] for r in rs]), 3)  # noqa: E731
                              if rs and all(r.get("cpu_ms_per_tick") for r in rs) else None)
            spd = lambda side: (round(statistics.median([van[k]["median_ms"] / side[k]["median_ms"]  # noqa: E731
                                                         for k in sorted(side) if k in van]), 2)
                                if any(k in van for k in side) else None)
            rchecks, rtext = verdict(legs[s]["rival"])
            _, ntext = verdict(legs[s]["new"])
            x = summary[s]
            x.update({"rival_ms": med(list(riv.values())), "rival_cpu": cpu(list(riv.values())),
                      "new_over_rival": ratios, "median_new_over_rival": round(statistics.median(ratios), 3) if ratios else None,
                      "rival_speedup": spd(riv), "new_speedup": spd(new), "rival_checks_pass": rchecks,
                      "rival_failed_legs": [r.get("error") for r in legs[s]["rival"] if not r.get("ok")],
                      "rival_checks": [r.get("checks") for r in legs[s]["rival"]]})
            md.append(f"| {s} | {x['rival_ms']} | {x['new_ms']} | **{x['median_new_over_rival']}** | {ratios} | "
                      f"{x['vanilla_ms'] or '-'} | {x['rival_speedup'] or '-'}x / {x['new_speedup'] or '-'}x | "
                      f"{x['rival_cpu']} / {x['new_cpu']} | {rtext} / {ntext} |")
    md.append("")
    for s in scens:
        md.append(f"## {s}")
        for name in ("old", "new"):
            for i, lines in enumerate(summary[s][f"{name}_phases"], 1):
                md.append(f"- {name} #{i}: " + "; ".join(lines))
            for i, groups in enumerate(summary[s][f"{name}_cpu_groups"], 1):
                if groups:
                    md.append(f"- {name} #{i} CPU ms/tick: " + ", ".join(f"{g} {v}" for g, v in groups.items()))
        for name in ("vanilla", "old", "new"):
            for i, mobs in enumerate(summary[s].get(f"{name}_mobs", []), 1):
                if mobs:
                    md.append(f"- {name} #{i} mobs after: " + ", ".join(f"{g} {n}" for g, n in mobs.items()))
        md.append("")
    (args.out / "summary.json").write_text(json.dumps(summary, indent=1))
    (args.out / "summary.md").write_text("\n".join(md) + "\n")
    print("\n".join(md))
    return 0


if __name__ == "__main__":
    sys.exit(main())
