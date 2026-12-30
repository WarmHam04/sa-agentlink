#!/bin/sh
# Optional private toolchain, or fall back to the caller's Java and Maven.
set -eu
cd "$(dirname "$0")/.."
tools="$HOME/.local/share/sa-agentlink"
if [ -x "$tools/amazon-corretto-21.jdk/Contents/Home/bin/java" ]; then
    export JAVA_HOME="$tools/amazon-corretto-21.jdk/Contents/Home"
    export PATH="$JAVA_HOME/bin:$tools/apache-maven-3.9.9/bin:$PATH"
fi
export PATH="$PATH:$HOME/.local/bin"
if ! command -v codex >/dev/null && [ -x /Applications/ChatGPT.app/Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS/codex ]; then
    export PATH="$PATH:/Applications/ChatGPT.app/Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS"
fi
if [ -d "$tools/repo" ]; then
    mvn -B -ntp "-Dmaven.repo.local=$tools/repo" verify
else
    mvn -B -ntp verify
fi
python3 -m unittest discover -s demo
exec python3 demo/run.py "$@"
