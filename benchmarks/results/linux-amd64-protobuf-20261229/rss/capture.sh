#!/bin/bash
set -euo pipefail
umask 077
exec 9>.bench.lock
flock 9
export LC_ALL=C
ulimit -c 0
root="$PWD"
src="$1"
shift
for name in "$@"; do
  mkdir "$name"
  image=$(mktemp -d /dev/shm/td-fixed.XXXXXXXX)
  ln -s "$image" "$name/images"
  cp "$src"/images/{truffledata-consumer,consumer-fixed-profile} "$image/"
  cp -R "$src"/{REVISION,tools} "$name/"
  (
    cd "$name"
    stat -f -c '%T' images/ >fs
    test "$(cat fs)" = tmpfs
    sha256sum images/* tools/bench/{fixed_work,fixed_profile}.py >score.sha256
    for file in images/*; do cmp "../$src/$file" "$file"; done
    date -u
    taskset -c 2 mpstat -P 12,36 1 3 >idle.txt
    bench() {
      python3 tools/bench/fixed_work.py --cpu 12 --perf /opt/elide-perf/perf --images images --revision "$(cat REVISION)" --protobuf-confirmation "$@"
    }
    bench --smoke --output runs/smoke >smoke.log
    taskset -c 2 stdbuf -oL mpstat -P 12,36 2 >coupling.txt &
    monitor=$!
    trap 'kill "$monitor" 2>/dev/null || true' EXIT
    bench --forks 8 --output runs/main >score.log
    sha256sum -c score.sha256
    date -u
    cat runs/main/winners.tsv
  )
done
