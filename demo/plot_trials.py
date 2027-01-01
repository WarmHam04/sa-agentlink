"""Render both observed wall times for each live policy. Pure SVG, no browser dependencies."""
import json
from pathlib import Path
from math import ceil

ROOT = Path(__file__).resolve().parents[1]
LABELS = {"FULL": "Full", "LEAST_LOAD": "Least load", "LEGACY": "Previous version",
          "NO_HISTORY": "No calibration", "NO_AFFINITY": "No affinity", "NO_RANK": "No path rank"}


def render(summary):
    rows = summary["live"]
    upper = max(30, ceil(max(max(row["block_ms"]) for row in rows.values()) / 30000) * 30)
    left, width = 214, 600
    parts = ['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 940 530" role="img">',
             '<title>Real workflow duration in seconds for each policy and task set</title>',
             '<rect width="940" height="530" fill="#101d30" rx="16"/>',
             '<g font-family="Arial, sans-serif" fill="#eef6ff">',
             '<text x="32" y="46" font-weight="bold" font-size="25">AgentLink · Live workflow time</text>',
             '<text x="33" y="76" font-size="15" fill="#b4c2d6">Seconds · lower is faster · two slots · one run per task set</text>']
    for k, color in enumerate(["#5cdfc4", "#a5b7ff"]):
        x = 658 + 125*k
        parts.append(f'<circle cx="{x}" cy="49" r="6" fill="{color}"/>')
        parts.append(f'<text x="{x+13}" y="54" font-size="15">Set {k+1}</text>')
    for i in range(7):
        x = left + i * width / 6
        parts.append(f'<path d="M{x} 126V485" stroke="#293954"/>')
        parts.append(f'<text x="{x}" text-anchor="middle" y="116" font-size="13">{upper*i/6:g}</text>')
    for i, (policy, label) in enumerate(LABELS.items()):
        y = 143 + 60*i
        parts.append(f'<text x="33" y="{y+14}" font-size="17">{label}</text>')
        for k, ms in enumerate(rows[policy]["block_ms"]):
            w = width * ms / (1000*upper)
            color = ["#5cdfc4", "#a5b7ff"][k]
            parts.append(f'<rect x="{left}" y="{y+19*k-7}" width="{w:.2f}" height="13" rx="3" fill="{color}"/>')
            parts.append(f'<text x="{left+w+9:.2f}" y="{y+19*k+4}" font-size="14">{ms/1000:.2f}</text>')
    parts.append('<text x="33" y="506" fill="#b4c2d6" font-size="14">Two different sets of four Python repairs. Timings include CLI startup and service latency.</text></g></svg>')
    return "\n".join(parts) + "\n"


if __name__ == "__main__":
    runs = ROOT / "docs" / "runs"
    (runs / "live.svg").write_text(render(json.loads((runs / "summary.json").read_text())))
