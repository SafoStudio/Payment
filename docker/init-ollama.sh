#!/bin/sh
set -eu

ollama serve &
ollama_pid=$!
trap 'kill "$ollama_pid" 2>/dev/null || true; wait "$ollama_pid" 2>/dev/null || true' EXIT
trap 'exit 1' INT TERM

attempt=0
until ollama list >/dev/null 2>&1; do
  attempt=$((attempt + 1))
  if [ "$attempt" -ge 30 ] || ! kill -0 "$ollama_pid" 2>/dev/null; then
    echo 'Ollama did not start in time to provision the diagnostic model' >&2
    exit 1
  fi
  sleep 1
done

model=qwen2.5:1.5b
if ! ollama show "$model" >/dev/null 2>&1; then
  ollama pull "$model"
fi
