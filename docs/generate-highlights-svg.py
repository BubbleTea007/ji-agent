#!/usr/bin/env python3
"""Generate dark and light highlights SVGs for ji-agent READMEs.

Matches the visual system of docs/generate-architecture-svg.py.
Benchmark numbers come directly from:
    ./mvnw -q -pl examples -am test-compile exec:java \
        -Dexec.mainClass=io.github.bubbletea007.ji.examples.CodeModeEvalBenchmarkExample

Usage:
    python3 docs/generate-highlights-svg.py
"""

from pathlib import Path

DOCS_DIR = Path(__file__).resolve().parent

THEMES = {
    "dark": {
        "bg_outer": "#090d16",
        "bg_outer_end": "#0d1322",
        "frame_stroke": "#1e293b",
        "dot_color": "#334155",
        "dot_opacity": "0.35",
        "glow_cyan": "#38bdf8",
        "glow_violet": "#8b5cf6",
        "glow_opacity": "0.14",
        "text_primary": "#f1f5f9",
        "text_secondary": "#94a3b8",
        "text_muted": "#64748b",
        "card_bg": "#111827",
        "card_stroke": "#243044",
        "inset_bg": "#0b1220",
        "inset_stroke": "#1f2b3f",
        "track_bg": "#0b1220",
        "track_stroke": "#1f2b3f",
        "bar_classic_a": "#475569",
        "bar_classic_b": "#64748b",
        "accent_cyan": "#38bdf8",
        "accent_cyan_bg": "#0c2438",
        "accent_cyan_stroke": "#164e63",
        "accent_violet": "#a78bfa",
        "accent_emerald": "#34d399",
        "accent_emerald_bg": "#0a2720",
        "accent_emerald_stroke": "#14533e",
        "core_grad_a": "#38bdf8",
        "core_grad_b": "#818cf8",
        "core_grad_c": "#34d399",
        "shadow_opacity": "0.42",
        "divider": "#1e293b",
    },
    "light": {
        "bg_outer": "#f8fafc",
        "bg_outer_end": "#f1f5f9",
        "frame_stroke": "#dbe3ee",
        "dot_color": "#94a3b8",
        "dot_opacity": "0.30",
        "glow_cyan": "#38bdf8",
        "glow_violet": "#818cf8",
        "glow_opacity": "0.10",
        "text_primary": "#0f172a",
        "text_secondary": "#475569",
        "text_muted": "#64748b",
        "card_bg": "#ffffff",
        "card_stroke": "#dbe4f0",
        "inset_bg": "#f8fafc",
        "inset_stroke": "#e2e8f0",
        "track_bg": "#f1f5f9",
        "track_stroke": "#e2e8f0",
        "bar_classic_a": "#94a3b8",
        "bar_classic_b": "#64748b",
        "accent_cyan": "#0284c7",
        "accent_cyan_bg": "#e0f2fe",
        "accent_cyan_stroke": "#bae6fd",
        "accent_violet": "#6d28d9",
        "accent_emerald": "#059669",
        "accent_emerald_bg": "#d1fae5",
        "accent_emerald_stroke": "#a7f3d0",
        "core_grad_a": "#0284c7",
        "core_grad_b": "#4f46e5",
        "core_grad_c": "#059669",
        "shadow_opacity": "0.07",
        "divider": "#e2e8f0",
    },
}

SANS = "-apple-system, BlinkMacSystemFont, 'Segoe UI', Inter, Helvetica, Arial, sans-serif"
MONO = "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace"


def render(t: dict[str, str]) -> str:
    return f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1168 316" width="1168" height="316" role="img" aria-label="ji-agent dependency footprint and runtime benchmarks">
  <defs>
    <linearGradient id="bgGrad" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="{t["bg_outer"]}"/>
      <stop offset="100%" stop-color="{t["bg_outer_end"]}"/>
    </linearGradient>
    <linearGradient id="heroNumGrad" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="{t["core_grad_a"]}"/>
      <stop offset="100%" stop-color="{t["core_grad_b"]}"/>
    </linearGradient>
    <linearGradient id="barClassic" x1="0" y1="0" x2="1" y2="0">
      <stop offset="0%" stop-color="{t["bar_classic_a"]}"/>
      <stop offset="100%" stop-color="{t["bar_classic_b"]}"/>
    </linearGradient>
    <linearGradient id="barFast" x1="0" y1="0" x2="1" y2="0">
      <stop offset="0%" stop-color="{t["core_grad_a"]}"/>
      <stop offset="100%" stop-color="{t["core_grad_c"]}"/>
    </linearGradient>
    <radialGradient id="glowCyan" cx="16%" cy="20%" r="45%">
      <stop offset="0%" stop-color="{t["glow_cyan"]}" stop-opacity="{t["glow_opacity"]}"/>
      <stop offset="100%" stop-color="{t["glow_cyan"]}" stop-opacity="0"/>
    </radialGradient>
    <radialGradient id="glowViolet" cx="86%" cy="22%" r="45%">
      <stop offset="0%" stop-color="{t["glow_violet"]}" stop-opacity="{t["glow_opacity"]}"/>
      <stop offset="100%" stop-color="{t["glow_violet"]}" stop-opacity="0"/>
    </radialGradient>
    <pattern id="dotGrid" width="24" height="24" patternUnits="userSpaceOnUse">
      <circle cx="12" cy="12" r="0.9" fill="{t["dot_color"]}" opacity="{t["dot_opacity"]}"/>
    </pattern>
    <filter id="cardShadow" x="-4%" y="-6%" width="108%" height="118%">
      <feDropShadow dx="0" dy="4" stdDeviation="10" flood-color="#000000" flood-opacity="{t["shadow_opacity"]}"/>
    </filter>
  </defs>

  <!-- Canvas frame -->
  <rect x="0.75" y="0.75" width="1166.5" height="314.5" rx="16" fill="url(#bgGrad)" stroke="{t["frame_stroke"]}" stroke-width="1.5"/>
  <rect x="1" y="1" width="1166" height="314" rx="16" fill="url(#dotGrid)"/>
  <rect x="1" y="1" width="1166" height="314" rx="16" fill="url(#glowCyan)"/>
  <rect x="1" y="1" width="1166" height="314" rx="16" fill="url(#glowViolet)"/>

  <!-- LEFT PANEL: Dependency Footprint -->
  <g filter="url(#cardShadow)">
    <rect x="28" y="28" width="500" height="260" rx="14" fill="{t["card_bg"]}" stroke="{t["card_stroke"]}" stroke-width="1"/>
  </g>
  <circle cx="58" cy="54" r="3.5" fill="{t["accent_cyan"]}"/>
  <text x="70" y="57.5" font-family="{MONO}" font-size="10.5" font-weight="600" letter-spacing="0.09em" fill="{t["text_muted"]}">DEPENDENCY FOOTPRINT</text>

  <!-- Hero stat: 1 -->
  <text x="52" y="114" font-family="{SANS}" font-size="52" font-weight="800" fill="url(#heroNumGrad)">1</text>
  <text x="96" y="94" font-family="{SANS}" font-size="16" font-weight="700" fill="{t["text_primary"]}">runtime dependency</text>
  <text x="96" y="113" font-family="{MONO}" font-size="11" fill="{t["text_secondary"]}">Jackson 3 · coexists with Spring Boot 3.x</text>

  <!-- Terminal tree inset -->
  <rect x="52" y="132" width="452" height="96" rx="9" fill="{t["inset_bg"]}" stroke="{t["inset_stroke"]}" stroke-width="1"/>
  <text x="68" y="156" font-family="{MONO}" font-size="11" fill="{t["text_muted"]}">$ ./mvnw dependency:tree -pl ji-agent-core</text>
  <text x="68" y="177" font-family="{MONO}" font-size="11.2" font-weight="600" fill="{t["text_primary"]}">io.github.bubbletea007:ji-agent-core:0.6.0</text>
  <text x="68" y="196" font-family="{MONO}" font-size="11.2" font-weight="600" fill="{t["accent_cyan"]}">\- tools.jackson.core:jackson-databind:3.3.1</text>
  <text x="68" y="214" xml:space="preserve" font-family="{MONO}" font-size="10.5" fill="{t["text_muted"]}">   +- jackson-annotations:2.23 · jackson-core:3.3.1</text>

  <!-- Exclusion pills -->
  <rect x="52" y="242" width="136" height="24" rx="12" fill="{t["accent_cyan_bg"]}" stroke="{t["accent_cyan_stroke"]}" stroke-width="1"/>
  <text x="120" y="257.5" text-anchor="middle" font-family="{MONO}" font-size="10.2" font-weight="600" fill="{t["accent_cyan"]}">No Vendor SDKs</text>

  <rect x="198" y="242" width="154" height="24" rx="12" fill="{t["accent_cyan_bg"]}" stroke="{t["accent_cyan_stroke"]}" stroke-width="1"/>
  <text x="275" y="257.5" text-anchor="middle" font-family="{MONO}" font-size="10.2" font-weight="600" fill="{t["accent_cyan"]}">No OkHttp / Reactor</text>

  <rect x="362" y="242" width="142" height="24" rx="12" fill="{t["accent_cyan_bg"]}" stroke="{t["accent_cyan_stroke"]}" stroke-width="1"/>
  <text x="433" y="257.5" text-anchor="middle" font-family="{MONO}" font-size="10.2" font-weight="600" fill="{t["accent_cyan"]}">No SLF4J / Kotlin</text>

  <!-- RIGHT PANEL: Benchmark & Guarantees -->
  <g filter="url(#cardShadow)">
    <rect x="552" y="28" width="588" height="260" rx="14" fill="{t["card_bg"]}" stroke="{t["card_stroke"]}" stroke-width="1"/>
  </g>
  <circle cx="582" cy="54" r="3.5" fill="{t["accent_emerald"]}"/>
  <text x="594" y="57.5" font-family="{MONO}" font-size="10.5" font-weight="600" letter-spacing="0.09em" fill="{t["text_muted"]}">CONTEXT BENCHMARK · 8-SERVICE LOG AUDIT</text>
  <rect x="1038" y="42" width="78" height="22" rx="11" fill="{t["accent_emerald_bg"]}" stroke="{t["accent_emerald_stroke"]}" stroke-width="1"/>
  <text x="1077" y="56.5" text-anchor="middle" font-family="{MONO}" font-size="10.5" font-weight="700" fill="{t["accent_emerald"]}">-99.8%</text>

  <!-- Bar 1: Classic tool loop -->
  <text x="576" y="88" font-family="{SANS}" font-size="12.5" font-weight="600" fill="{t["text_secondary"]}">Classic tool loop</text>
  <text x="1116" y="88" text-anchor="end" font-family="{MONO}" font-size="11.2" fill="{t["text_muted"]}">9 turns · 143,167 chars</text>
  <rect x="576" y="96" width="540" height="20" rx="6" fill="{t["track_bg"]}" stroke="{t["track_stroke"]}" stroke-width="1"/>
  <rect x="576" y="96" width="540" height="20" rx="6" fill="url(#barClassic)"/>

  <!-- Bar 2: ji-codemode (GraalJS) -->
  <text x="576" y="139" font-family="{SANS}" font-size="12.5" font-weight="700" fill="{t["text_primary"]}">ji-codemode (GraalJS ES2024)</text>
  <text x="1116" y="139" text-anchor="end" font-family="{MONO}" font-size="11.2" font-weight="700" fill="{t["accent_emerald"]}">2 turns · 267 chars</text>
  <rect x="576" y="147" width="540" height="20" rx="6" fill="{t["track_bg"]}" stroke="{t["track_stroke"]}" stroke-width="1"/>
  <rect x="576" y="147" width="10" height="20" rx="5" fill="url(#barFast)"/>

  <!-- Divider -->
  <line x1="576" y1="186" x2="1116" y2="186" stroke="{t["divider"]}" stroke-width="1"/>

  <!-- Bottom stat tile 1 -->
  <rect x="576" y="200" width="262" height="66" rx="10" fill="{t["inset_bg"]}" stroke="{t["inset_stroke"]}" stroke-width="1"/>
  <text x="594" y="236" font-family="{SANS}" font-size="28" font-weight="800" fill="{t["accent_violet"]}">0</text>
  <text x="620" y="227" font-family="{SANS}" font-size="13" font-weight="700" fill="{t["text_primary"]}">parked threads</text>
  <text x="620" y="245" font-family="{MONO}" font-size="10.2" fill="{t["text_muted"]}">Approval.durable() · CAS resume</text>

  <!-- Bottom stat tile 2 -->
  <rect x="854" y="200" width="262" height="66" rx="10" fill="{t["inset_bg"]}" stroke="{t["inset_stroke"]}" stroke-width="1"/>
  <text x="872" y="236" font-family="{SANS}" font-size="24" font-weight="800" fill="{t["accent_emerald"]}">15/15</text>
  <text x="942" y="227" font-family="{SANS}" font-size="13" font-weight="700" fill="{t["text_primary"]}">ArchUnit rules</text>
  <text x="942" y="245" font-family="{MONO}" font-size="9.8" fill="{t["text_muted"]}">Acyclic DAG · 0 API leakage</text>
</svg>
'''


def main() -> None:
    for name, theme in THEMES.items():
        out = DOCS_DIR / f"highlights-{name}.svg"
        out.write_text(render(theme), encoding="utf-8")
        print(f"wrote {out}")


if __name__ == "__main__":
    main()
