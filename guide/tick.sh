#!/bin/bash
set -u
cd "$(dirname "$(realpath "$0")")"
./serve.sh ensure >/dev/null 2>&1 || true
exec /usr/bin/python3 refresh_status.py

