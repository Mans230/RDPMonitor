"""One-shot renderer so the monitor releases the plotting stack after each report."""
import json
import sys
from datetime import datetime


def render_upload(plt, samples, name):
    xs = [s[0] for s in samples]
    gbs = [(s[2] or 0) / (1024 ** 3) for s in samples]
    fig, ax = plt.subplots(figsize=(9, 4.5))
    ax.plot(xs, gbs, color="#2563eb", linewidth=2, marker="o", markersize=3)
    ax.set_title("Upload progress - " + name)
    ax.set_xlabel("Minutes")
    ax.set_ylabel("Uploaded (GB)")
    ax.grid(True, alpha=0.3)
    fig.tight_layout()
    return fig


def render_usage(plt, points, hours, warning, critical):
    ts = [datetime.fromtimestamp(row["t"]) for row in points]
    cpus = [row["c"] for row in points]
    rams = [row["r"] for row in points]
    fig, ax = plt.subplots(figsize=(10, 4.5), dpi=110)
    ax.plot(ts, cpus, label="CPU %", color="#e74c3c", linewidth=1.4)
    ax.plot(ts, rams, label="RAM %", color="#3498db", linewidth=1.4)
    ax.axhline(warning, color="gray",
               linestyle="--", linewidth=0.8, alpha=0.6)
    ax.axhline(critical, color="red",
               linestyle="--", linewidth=0.8, alpha=0.4)
    ax.set_ylim(0, 100)
    ax.set_ylabel("Percent %")
    ax.set_title(f"CPU / RAM - last {hours}h")
    ax.grid(alpha=0.3)
    ax.legend(loc="upper left")
    fig.autofmt_xdate()
    fig.tight_layout()

    return fig


if __name__ == "__main__":
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    kind, path, args = json.load(sys.stdin.buffer)
    renderer = {"usage": render_usage, "upload": render_upload}[kind]
    renderer(plt, *args).savefig(path, dpi=110)
