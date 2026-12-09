#!/usr/bin/env bash
# Starts Redis on the current kubectl context and forwards it to localhost:${PORT:-16379}.
# Then:  export LLMATE_TEST_REDIS=redis://localhost:16379 && mvn test
# Stop:  tools/redis/up.sh down
set -euo pipefail
cd "$(dirname "$0")"
PORT="${PORT:-16379}"
if [ "${1:-}" = "down" ]; then
  pkill -f "port-forward svc/llmate-redis" || true
  kubectl delete -f redis.yaml --ignore-not-found
  exit 0
fi
kubectl apply -f redis.yaml
kubectl rollout status deploy/llmate-redis --timeout=120s
pkill -f "port-forward svc/llmate-redis" || true
nohup kubectl port-forward svc/llmate-redis "$PORT:6379" >/tmp/llmate-redis-pf.log 2>&1 &
sleep 2
echo "export LLMATE_TEST_REDIS=redis://localhost:$PORT"
