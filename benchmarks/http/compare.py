from statistics import median
import csv, sys

for filename in sys.argv[1:]:
    print(filename)
    d = {}
    for case, r, n, v in csv.reader(open(filename)):
        d.setdefault(case, {}).setdefault(n, {})[int(r)] = float(v)
    for k, t in d.items():
        if any(set(v) != set(range(24)) for v in t.values()):
            raise ValueError(f"Incomplete capture for {k}")
        a = "batch" if "batch" in t else "frame"
        fastest = min((median(v.values()), n) for n, v in t.items() if n != a)[1]
        ratios = [t[fastest][r] / v for r, v in t[a].items()]
        print(
            "%s %s %.2f %s %.2f %.2fx %d/%d"
            % (
                k,
                a,
                median(t[a].values()),
                fastest,
                median(t[fastest].values()),
                median(ratios),
                sum(v > 1 for v in ratios),
                len(ratios),
            )
        )
