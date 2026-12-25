#!/usr/bin/env python3
"""Generate dark and light architecture SVGs for ji-agent READMEs.

Usage:
    python3 docs/generate-architecture-svg.py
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
        "glow_emerald": "#10b981",
        "glow_opacity": "0.14",
        "text_primary": "#f1f5f9",
        "text_secondary": "#94a3b8",
        "text_muted": "#64748b",
        "card_bg": "#111827",
        "card_stroke": "#243044",
        "core_bg": "#0d1424",
        "core_bg_end": "#10192d",
        "micro_bg": "#111c33",
        "micro_bg_end": "#161d36",
        "stage_bg": "#0b1220",
        "stage_stroke": "#334155",
        "chip_bg": "#0b1220",
        "chip_stroke": "#1f2b3f",
        "pill_bg": "#131d31",
        "pill_stroke": "#263449",
        "rail_bg": "#0d1424",
        "rail_stroke": "#1f2b3f",
        "accent_cyan": "#38bdf8",
        "accent_cyan_bg": "#0c2438",
        "accent_cyan_stroke": "#164e63",
        "accent_violet": "#a78bfa",
        "accent_violet_bg": "#1e1638",
        "accent_violet_stroke": "#3b2c68",
        "accent_emerald": "#34d399",
        "accent_emerald_bg": "#0a2720",
        "accent_emerald_stroke": "#14533e",
        "accent_amber": "#fbbf24",
        "wire_muted": "#475569",
        "wire_cyan": "#38bdf8",
        "wire_violet": "#a78bfa",
        "shadow_opacity": "0.45",
        "core_grad_a": "#38bdf8",
        "core_grad_b": "#818cf8",
        "core_grad_c": "#a78bfa",
    },
    "light": {
        "bg_outer": "#f8fafc",
        "bg_outer_end": "#f1f5f9",
        "frame_stroke": "#dbe3ee",
        "dot_color": "#94a3b8",
        "dot_opacity": "0.32",
        "glow_cyan": "#38bdf8",
        "glow_violet": "#818cf8",
        "glow_emerald": "#10b981",
        "glow_opacity": "0.10",
        "text_primary": "#0f172a",
        "text_secondary": "#475569",
        "text_muted": "#64748b",
        "card_bg": "#ffffff",
        "card_stroke": "#dbe4f0",
        "core_bg": "#ffffff",
        "core_bg_end": "#f8fbff",
        "micro_bg": "#f5f8ff",
        "micro_bg_end": "#f7f5ff",
        "stage_bg": "#ffffff",
        "stage_stroke": "#cbd5e1",
        "chip_bg": "#f8fafc",
        "chip_stroke": "#e2e8f0",
        "pill_bg": "#ffffff",
        "pill_stroke": "#dbe4f0",
        "rail_bg": "#ffffff",
        "rail_stroke": "#dbe4f0",
        "accent_cyan": "#0284c7",
        "accent_cyan_bg": "#e0f2fe",
        "accent_cyan_stroke": "#bae6fd",
        "accent_violet": "#6d28d9",
        "accent_violet_bg": "#ede9fe",
        "accent_violet_stroke": "#ddd6fe",
        "accent_emerald": "#059669",
        "accent_emerald_bg": "#d1fae5",
        "accent_emerald_stroke": "#a7f3d0",
        "accent_amber": "#d97706",
        "wire_muted": "#94a3b8",
        "wire_cyan": "#0284c7",
        "wire_violet": "#7c3aed",
        "shadow_opacity": "0.08",
        "core_grad_a": "#0284c7",
        "core_grad_b": "#4f46e5",
        "core_grad_c": "#7c3aed",
    },
}

SANS = "-apple-system, BlinkMacSystemFont, 'Segoe UI', Inter, Helvetica, Arial, sans-serif"
MONO = "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace"


def render(theme_name: str, t: dict[str, str]) -> str:
    return f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1168 576" width="1168" height="576" role="img" aria-label="ji-agent Runtime Architecture">
  <defs>
    <linearGradient id="bgGrad" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="{t["bg_outer"]}"/>
      <stop offset="100%" stop-color="{t["bg_outer_end"]}"/>
    </linearGradient>

    <linearGradient id="coreGrad" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="{t["core_bg"]}"/>
      <stop offset="100%" stop-color="{t["core_bg_end"]}"/>
    </linearGradient>

    <linearGradient id="coreBorderGrad" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="{t["core_grad_a"]}" stop-opacity="0.72"/>
      <stop offset="50%" stop-color="{t["core_grad_b"]}" stop-opacity="0.58"/>
      <stop offset="100%" stop-color="{t["core_grad_c"]}" stop-opacity="0.72"/>
    </linearGradient>

    <linearGradient id="microBgGrad" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="{t["micro_bg"]}"/>
      <stop offset="100%" stop-color="{t["micro_bg_end"]}"/>
    </linearGradient>

    <linearGradient id="microBorderGrad" x1="0" y1="0" x2="1" y2="0">
      <stop offset="0%" stop-color="{t["core_grad_a"]}" stop-opacity="0.68"/>
      <stop offset="100%" stop-color="{t["core_grad_c"]}" stop-opacity="0.68"/>
    </linearGradient>

    <!-- Use userSpaceOnUse so horizontal wires render cleanly across all SVG engines -->
    <linearGradient id="wireInCyan" gradientUnits="userSpaceOnUse" x1="254" y1="0" x2="306" y2="0">
      <stop offset="0%" stop-color="{t["accent_cyan"]}" stop-opacity="0.65"/>
      <stop offset="100%" stop-color="{t["accent_cyan"]}" stop-opacity="0.95"/>
    </linearGradient>

    <linearGradient id="wireInEmerald" gradientUnits="userSpaceOnUse" x1="254" y1="0" x2="306" y2="0">
      <stop offset="0%" stop-color="{t["accent_emerald"]}" stop-opacity="0.65"/>
      <stop offset="100%" stop-color="{t["accent_emerald"]}" stop-opacity="0.95"/>
    </linearGradient>

    <linearGradient id="wireInViolet" gradientUnits="userSpaceOnUse" x1="254" y1="0" x2="306" y2="0">
      <stop offset="0%" stop-color="{t["accent_violet"]}" stop-opacity="0.65"/>
      <stop offset="100%" stop-color="{t["accent_violet"]}" stop-opacity="0.95"/>
    </linearGradient>

    <linearGradient id="wireOutCyan" gradientUnits="userSpaceOnUse" x1="836" y1="0" x2="888" y2="0">
      <stop offset="0%" stop-color="{t["core_grad_b"]}" stop-opacity="0.88"/>
      <stop offset="100%" stop-color="{t["wire_cyan"]}" stop-opacity="0.98"/>
    </linearGradient>

    <linearGradient id="wireOutViolet" gradientUnits="userSpaceOnUse" x1="836" y1="0" x2="888" y2="0">
      <stop offset="0%" stop-color="{t["core_grad_b"]}" stop-opacity="0.88"/>
      <stop offset="100%" stop-color="{t["wire_violet"]}" stop-opacity="0.98"/>
    </linearGradient>

    <radialGradient id="ambientLeft" cx="0.20" cy="0.30" r="0.45">
      <stop offset="0%" stop-color="{t["glow_cyan"]}" stop-opacity="{t["glow_opacity"]}"/>
      <stop offset="100%" stop-color="{t["glow_cyan"]}" stop-opacity="0"/>
    </radialGradient>

    <radialGradient id="ambientCenter" cx="0.50" cy="0.52" r="0.42">
      <stop offset="0%" stop-color="{t["glow_violet"]}" stop-opacity="{t["glow_opacity"]}"/>
      <stop offset="100%" stop-color="{t["glow_violet"]}" stop-opacity="0"/>
    </radialGradient>

    <radialGradient id="ambientRight" cx="0.86" cy="0.72" r="0.35">
      <stop offset="0%" stop-color="{t["glow_emerald"]}" stop-opacity="{t["glow_opacity"]}"/>
      <stop offset="100%" stop-color="{t["glow_emerald"]}" stop-opacity="0"/>
    </radialGradient>

    <pattern id="dotGrid" width="20" height="20" patternUnits="userSpaceOnUse">
      <circle cx="2" cy="2" r="0.95" fill="{t["dot_color"]}" fill-opacity="{t["dot_opacity"]}"/>
    </pattern>

    <filter id="cardShadow" x="-8%" y="-8%" width="116%" height="124%">
      <feDropShadow dx="0" dy="4" stdDeviation="6" flood-color="#020617" flood-opacity="{t["shadow_opacity"]}"/>
    </filter>

    <clipPath id="outerClip">
      <rect x="1" y="1" width="1166" height="574" rx="20"/>
    </clipPath>
  </defs>

  <!-- Outer Canvas -->
  <g clip-path="url(#outerClip)">
    <rect x="1" y="1" width="1166" height="574" rx="20" fill="url(#bgGrad)"/>
    <rect x="1" y="1" width="1166" height="574" fill="url(#dotGrid)"/>
    <rect x="1" y="1" width="1166" height="574" fill="url(#ambientLeft)"/>
    <rect x="1" y="1" width="1166" height="574" fill="url(#ambientCenter)"/>
    <rect x="1" y="1" width="1166" height="574" fill="url(#ambientRight)"/>
  </g>
  <rect x="1" y="1" width="1166" height="574" rx="20" fill="none" stroke="{t["frame_stroke"]}" stroke-width="1.2"/>

  <!-- Top Header Strip -->
  <g>
    <circle cx="44" cy="39" r="8" fill="{t["accent_cyan"]}" fill-opacity="0.16"/>
    <circle cx="44" cy="39" r="3.6" fill="{t["accent_cyan"]}"/>
    <text x="61" y="43" font-family="{SANS}" font-size="13.5" font-weight="700" letter-spacing="0.08em" fill="{t["text_primary"]}">JI-AGENT</text>
    <text x="142" y="43" font-family="{MONO}" font-size="11.5" font-weight="500" letter-spacing="0.06em" fill="{t["text_muted"]}">/  RUNTIME ARCHITECTURE</text>

    <!-- Header Pills (right-aligned to x=1132) -->
    <rect x="666" y="26" width="166" height="25" rx="12.5" fill="{t["pill_bg"]}" stroke="{t["pill_stroke"]}" stroke-width="1"/>
    <circle cx="680" cy="38.5" r="3" fill="{t["accent_cyan"]}"/>
    <text x="690" y="42.5" font-family="{MONO}" font-size="10.5" font-weight="600" fill="{t["text_secondary"]}">Java 21 · VThreads</text>

    <rect x="842" y="26" width="150" height="25" rx="12.5" fill="{t["pill_bg"]}" stroke="{t["pill_stroke"]}" stroke-width="1"/>
    <circle cx="856" cy="38.5" r="3" fill="{t["accent_emerald"]}"/>
    <text x="866" y="42.5" font-family="{MONO}" font-size="10.5" font-weight="600" fill="{t["text_secondary"]}">1 Dep · Jackson 3</text>

    <rect x="1002" y="26" width="130" height="25" rx="12.5" fill="{t["pill_bg"]}" stroke="{t["pill_stroke"]}" stroke-width="1"/>
    <circle cx="1016" cy="38.5" r="3" fill="{t["accent_violet"]}"/>
    <text x="1026" y="42.5" font-family="{MONO}" font-size="10.5" font-weight="600" fill="{t["text_secondary"]}">ArchUnit 15/15</text>
  </g>

  <!-- Subtle Header Divider -->
  <line x1="36" y1="64" x2="1132" y2="64" stroke="{t["frame_stroke"]}" stroke-width="1" stroke-opacity="0.7"/>

  <!-- ================= COLUMN 1: ENTRY SURFACES (x=36..254, w=218) ================= -->
  <text x="38" y="90" font-family="{MONO}" font-size="10.5" font-weight="700" letter-spacing="0.12em" fill="{t["text_muted"]}">ENTRY SURFACES</text>

  <!-- Entry Card 1: Java 21 SDK -->
  <rect x="36" y="106" width="218" height="114" rx="14" fill="{t["card_bg"]}" stroke="{t["card_stroke"]}" stroke-width="1.1" filter="url(#cardShadow)"/>
  <g>
    <rect x="36" y="125" width="3.5" height="76" rx="1.75" fill="{t["accent_cyan"]}"/>
    <rect x="52" y="121" width="24" height="24" rx="7" fill="{t["accent_cyan_bg"]}" stroke="{t["accent_cyan_stroke"]}" stroke-width="1"/>
    <path d="M60 129l-4 4 4 4M68 129l4 4-4 4" fill="none" stroke="{t["accent_cyan"]}" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/>
    <text x="85" y="137.5" font-family="{SANS}" font-size="13.5" font-weight="700" fill="{t["text_primary"]}">Java 21 SDK</text>
    <text x="52" y="169" font-family="{MONO}" font-size="10.8" fill="{t["text_secondary"]}">Agent.builder() · stream()</text>
    <rect x="52" y="185" width="164" height="21" rx="6" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <text x="134" y="199" text-anchor="middle" font-family="{MONO}" font-size="9.5" font-weight="600" fill="{t["text_muted"]}">Record Tools · RunContext</text>
  </g>

  <!-- Entry Card 2: Spring Boot 4 -->
  <rect x="36" y="244" width="218" height="114" rx="14" fill="{t["card_bg"]}" stroke="{t["card_stroke"]}" stroke-width="1.1" filter="url(#cardShadow)"/>
  <g>
    <rect x="36" y="263" width="3.5" height="76" rx="1.75" fill="{t["accent_emerald"]}"/>
    <rect x="52" y="259" width="24" height="24" rx="7" fill="{t["accent_emerald_bg"]}" stroke="{t["accent_emerald_stroke"]}" stroke-width="1"/>
    <path d="M64 265c4.5 0 6.5 3 6.5 6.5 0 3.2-2.6 5.5-6.5 5.5-2.8 0-5-1.6-5.5-4.2 1.8.8 4.4.4 6.2-1.4 1.2-1.2 1.8-2.6 1.8-4.2-2 .7-4.5 2-6.5 4.2-.6-3.7 1.3-6.4 4-6.4z" fill="none" stroke="{t["accent_emerald"]}" stroke-width="1.4" stroke-linejoin="round"/>
    <text x="85" y="275.5" font-family="{SANS}" font-size="13.5" font-weight="700" fill="{t["text_primary"]}">Spring Boot 4</text>
    <text x="52" y="307" font-family="{MONO}" font-size="10.8" fill="{t["text_secondary"]}">ji.* · @Tool · VThreads</text>
    <rect x="52" y="323" width="152" height="21" rx="6" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <text x="128" y="337" text-anchor="middle" font-family="{MONO}" font-size="9.5" font-weight="600" fill="{t["text_muted"]}">ji-spring-boot-starter</text>
  </g>

  <!-- Entry Card 3: IDE · ACP v1 -->
  <rect x="36" y="382" width="218" height="114" rx="14" fill="{t["card_bg"]}" stroke="{t["card_stroke"]}" stroke-width="1.1" filter="url(#cardShadow)"/>
  <g>
    <rect x="36" y="401" width="3.5" height="76" rx="1.75" fill="{t["accent_violet"]}"/>
    <rect x="52" y="397" width="24" height="24" rx="7" fill="{t["accent_violet_bg"]}" stroke="{t["accent_violet_stroke"]}" stroke-width="1"/>
    <rect x="57.5" y="403" width="13" height="12" rx="2" fill="none" stroke="{t["accent_violet"]}" stroke-width="1.5"/>
    <path d="M60.5 407.5l2.5 2-2.5 2M65 411.5h3" fill="none" stroke="{t["accent_violet"]}" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round"/>
    <text x="85" y="413.5" font-family="{SANS}" font-size="13.5" font-weight="700" fill="{t["text_primary"]}">IDE · ACP v1</text>
    <text x="52" y="445" font-family="{SANS}" font-size="11.5" fill="{t["text_secondary"]}">JetBrains IDEs · Zed</text>
    <rect x="52" y="461" width="146" height="21" rx="6" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <text x="125" y="475" text-anchor="middle" font-family="{MONO}" font-size="9.5" font-weight="600" fill="{t["text_muted"]}">ji-acp · stdio JSON-RPC</text>
  </g>

  <!-- Connectors: Left -> Core (x=254..306) -->
  <g fill="none" stroke-width="1.7" stroke-linecap="round">
    <path d="M254 163 L 306 163" stroke="url(#wireInCyan)"/>
    <path d="M254 301 L 306 301" stroke="url(#wireInEmerald)"/>
    <path d="M254 439 L 306 439" stroke="url(#wireInViolet)"/>
    <circle cx="254" cy="163" r="3.2" fill="{t["accent_cyan"]}"/>
    <circle cx="254" cy="301" r="3.2" fill="{t["accent_emerald"]}"/>
    <circle cx="254" cy="439" r="3.2" fill="{t["accent_violet"]}"/>
    <circle cx="306" cy="163" r="3.6" fill="{t["accent_cyan"]}"/>
    <circle cx="306" cy="301" r="3.6" fill="{t["accent_emerald"]}"/>
    <circle cx="306" cy="439" r="3.6" fill="{t["accent_violet"]}"/>
  </g>

  <!-- ================= COLUMN 2: JI-AGENT-CORE (x=306..836, w=530) ================= -->
  <g filter="url(#cardShadow)">
    <rect x="306" y="78" width="530" height="418" rx="18" fill="url(#coreGrad)" stroke="url(#coreBorderGrad)" stroke-width="1.5"/>
  </g>

  <!-- Core Header -->
  <text x="328" y="103" font-family="{MONO}" font-size="13.5" font-weight="700" fill="{t["text_primary"]}">ji-agent-core</text>
  <text x="444" y="103" font-family="{SANS}" font-size="11.5" font-weight="500" fill="{t["text_muted"]}">Pure Runtime Kernel</text>
  <rect x="572" y="87" width="244" height="22" rx="11" fill="{t["accent_cyan_bg"]}" stroke="{t["accent_cyan_stroke"]}" stroke-width="1"/>
  <text x="694" y="101.5" text-anchor="middle" font-family="{MONO}" font-size="9.4" font-weight="600" fill="{t["accent_cyan"]}">Zero FS · Zero Process · Zero Backdoors</text>

  <!-- Sub-layer 1: AgentSession (ji.session) -->
  <rect x="326" y="122" width="490" height="78" rx="13" fill="{t["card_bg"]}" stroke="{t["card_stroke"]}" stroke-width="1.1"/>
  <rect x="340" y="134" width="76" height="20" rx="6" fill="{t["accent_cyan_bg"]}" stroke="{t["accent_cyan_stroke"]}" stroke-width="1"/>
  <text x="378" y="147.5" text-anchor="middle" font-family="{MONO}" font-size="10" font-weight="700" fill="{t["accent_cyan"]}">ji.session</text>
  <text x="427" y="148.5" font-family="{SANS}" font-size="13.5" font-weight="700" fill="{t["text_primary"]}">SessionManager</text>
  <text x="545" y="148.5" font-family="{MONO}" font-size="10.5" fill="{t["text_muted"]}">+ SessionStore SPI</text>

  <!-- Session Feature Chips -->
  <g>
    <rect x="340" y="165" width="124" height="22" rx="6" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <text x="402" y="179.5" text-anchor="middle" font-family="{MONO}" font-size="10" fill="{t["text_secondary"]}">Append-Only Log</text>

    <rect x="472" y="165" width="102" height="22" rx="6" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <text x="523" y="179.5" text-anchor="middle" font-family="{MONO}" font-size="10" fill="{t["text_secondary"]}">Checkpoint CAS</text>

    <rect x="582" y="165" width="96" height="22" rx="6" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <text x="630" y="179.5" text-anchor="middle" font-family="{MONO}" font-size="10" fill="{t["text_secondary"]}">Prefix fork()</text>

    <rect x="686" y="165" width="116" height="22" rx="6" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <text x="744" y="179.5" text-anchor="middle" font-family="{MONO}" font-size="10" fill="{t["text_secondary"]}">Durable Resume</text>
  </g>

  <!-- Vertical Link: Session -> Microkernel -->
  <line x1="571" y1="200" x2="571" y2="222" stroke="{t["accent_cyan"]}" stroke-width="1.6"/>
  <path d="M567 217l4 5 4-5" fill="none" stroke="{t["accent_cyan"]}" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/>

  <!-- Sub-layer 2: 4-Stage Composable Microkernel (ji.core) -->
  <rect x="326" y="224" width="490" height="130" rx="14" fill="url(#microBgGrad)" stroke="url(#microBorderGrad)" stroke-width="1.4"/>
  <rect x="340" y="236" width="58" height="20" rx="6" fill="{t["accent_violet_bg"]}" stroke="{t["accent_violet_stroke"]}" stroke-width="1"/>
  <text x="369" y="249.5" text-anchor="middle" font-family="{MONO}" font-size="10" font-weight="700" fill="{t["accent_violet"]}">ji.core</text>
  <text x="408" y="250.5" font-family="{SANS}" font-size="13.5" font-weight="700" fill="{t["text_primary"]}">4-Stage Composable Microkernel</text>
  <text x="802" y="250" text-anchor="end" font-family="{MONO}" font-size="10" font-weight="600" fill="{t["accent_violet"]}">AgentInterceptor</text>

  <!-- 4 Pipeline Stages: Run -> Turn -> Model -> Tool -->
  <g>
    <rect x="342" y="267" width="98" height="48" rx="10" fill="{t["stage_bg"]}" stroke="{t["stage_stroke"]}" stroke-width="1.2"/>
    <text x="391" y="288" text-anchor="middle" font-family="{SANS}" font-size="13" font-weight="700" fill="{t["text_primary"]}">Run</text>
    <text x="391" y="304" text-anchor="middle" font-family="{MONO}" font-size="9.5" fill="{t["text_muted"]}">lifecycle</text>

    <line x1="440" y1="291" x2="459" y2="291" stroke="{t["accent_cyan"]}" stroke-width="1.6"/>
    <path d="M455 287l4.5 4-4.5 4" fill="none" stroke="{t["accent_cyan"]}" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/>

    <rect x="462" y="267" width="98" height="48" rx="10" fill="{t["stage_bg"]}" stroke="{t["stage_stroke"]}" stroke-width="1.2"/>
    <text x="511" y="288" text-anchor="middle" font-family="{SANS}" font-size="13" font-weight="700" fill="{t["text_primary"]}">Turn</text>
    <text x="511" y="304" text-anchor="middle" font-family="{MONO}" font-size="9.5" fill="{t["text_muted"]}">prompt · state</text>

    <line x1="560" y1="291" x2="579" y2="291" stroke="{t["accent_cyan"]}" stroke-width="1.6"/>
    <path d="M575 287l4.5 4-4.5 4" fill="none" stroke="{t["accent_cyan"]}" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/>

    <rect x="582" y="267" width="98" height="48" rx="10" fill="{t["stage_bg"]}" stroke="{t["accent_cyan"]}" stroke-opacity="0.70" stroke-width="1.2"/>
    <text x="631" y="288" text-anchor="middle" font-family="{SANS}" font-size="13" font-weight="700" fill="{t["text_primary"]}">Model</text>
    <text x="631" y="304" text-anchor="middle" font-family="{MONO}" font-size="9.5" fill="{t["accent_cyan"]}">SSE stream</text>

    <line x1="680" y1="291" x2="699" y2="291" stroke="{t["accent_violet"]}" stroke-width="1.6"/>
    <path d="M695 287l4.5 4-4.5 4" fill="none" stroke="{t["accent_violet"]}" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/>

    <rect x="702" y="267" width="98" height="48" rx="10" fill="{t["stage_bg"]}" stroke="{t["accent_violet"]}" stroke-opacity="0.70" stroke-width="1.2"/>
    <text x="751" y="288" text-anchor="middle" font-family="{SANS}" font-size="13" font-weight="700" fill="{t["text_primary"]}">Tool</text>
    <text x="751" y="304" text-anchor="middle" font-family="{MONO}" font-size="9.5" fill="{t["accent_violet"]}">batch · RAW</text>
  </g>

  <!-- Microkernel Capabilities Line -->
  <text x="571" y="339" text-anchor="middle" font-family="{MONO}" font-size="9.5" fill="{t["text_secondary"]}">RunContext · RAW Barrier · Mid-Batch Steer · Approval.durable() · Handoff</text>

  <!-- Vertical Link: Microkernel <-> Middleware -->
  <line x1="571" y1="354" x2="571" y2="380" stroke="{t["accent_emerald"]}" stroke-width="1.5" stroke-dasharray="3 2.5"/>
  <rect x="511" y="359" width="120" height="16" rx="8" fill="{t["core_bg"]}" stroke="{t["accent_emerald_stroke"]}" stroke-width="1"/>
  <text x="571" y="370" text-anchor="middle" font-family="{MONO}" font-size="8.8" font-weight="600" fill="{t["accent_emerald"]}">public API only</text>

  <!-- Sub-layer 3: Zero-Backdoor Middleware (ji.middleware) -->
  <rect x="326" y="382" width="490" height="98" rx="13" fill="{t["card_bg"]}" stroke="{t["card_stroke"]}" stroke-width="1.1"/>
  <rect x="340" y="394" width="96" height="20" rx="6" fill="{t["accent_emerald_bg"]}" stroke="{t["accent_emerald_stroke"]}" stroke-width="1"/>
  <text x="388" y="407.5" text-anchor="middle" font-family="{MONO}" font-size="10" font-weight="700" fill="{t["accent_emerald"]}">ji.middleware</text>
  <text x="446" y="408.5" font-family="{SANS}" font-size="13" font-weight="700" fill="{t["text_primary"]}">Built-In Plugins &amp; Guardrails</text>
  <text x="802" y="408" text-anchor="end" font-family="{MONO}" font-size="10" fill="{t["text_muted"]}">AgentPlugin</text>

  <!-- 4 Middleware Cards -->
  <g>
    <rect x="340" y="422" width="110" height="46" rx="9" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <text x="395" y="441.5" text-anchor="middle" font-family="{SANS}" font-size="11.5" font-weight="700" fill="{t["text_primary"]}">ToolSearch</text>
    <text x="395" y="456.5" text-anchor="middle" font-family="{MONO}" font-size="9.2" fill="{t["text_muted"]}">BM25 · Deferred</text>

    <rect x="457" y="422" width="110" height="46" rx="9" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <text x="512" y="441.5" text-anchor="middle" font-family="{SANS}" font-size="11.5" font-weight="700" fill="{t["text_primary"]}">Subagents</text>
    <text x="512" y="456.5" text-anchor="middle" font-family="{MONO}" font-size="9.2" fill="{t["text_muted"]}">Async VThreads</text>

    <rect x="574" y="422" width="110" height="46" rx="9" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <text x="629" y="441.5" text-anchor="middle" font-family="{SANS}" font-size="11.5" font-weight="700" fill="{t["text_primary"]}">Compactor</text>
    <text x="629" y="456.5" text-anchor="middle" font-family="{MONO}" font-size="9.2" fill="{t["text_muted"]}">2-Stage · Usage</text>

    <rect x="691" y="422" width="111" height="46" rx="9" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <text x="746.5" y="441.5" text-anchor="middle" font-family="{SANS}" font-size="11.5" font-weight="700" fill="{t["text_primary"]}">Guardrails</text>
    <text x="746.5" y="456.5" text-anchor="middle" font-family="{MONO}" font-size="9.2" fill="{t["text_muted"]}">Loop · Offload</text>
  </g>

  <!-- Connectors: Core -> Right (x=836..888) -->
  <g fill="none" stroke-width="1.75" stroke-linecap="round">
    <path d="M836 258 C 862 258, 862 190, 888 190" stroke="url(#wireOutCyan)"/>
    <path d="M836 330 C 862 330, 862 392, 888 392" stroke="url(#wireOutViolet)"/>
    <circle cx="836" cy="258" r="3.6" fill="{t["accent_cyan"]}"/>
    <circle cx="836" cy="330" r="3.6" fill="{t["accent_violet"]}"/>
    <circle cx="888" cy="190" r="3.6" fill="{t["accent_cyan"]}"/>
    <circle cx="888" cy="392" r="3.6" fill="{t["accent_violet"]}"/>
  </g>

  <!-- ================= COLUMN 3: PROVIDERS & ADD-ONS (x=888..1132, w=244) ================= -->
  <text x="890" y="90" font-family="{MONO}" font-size="10.5" font-weight="700" letter-spacing="0.12em" fill="{t["text_muted"]}">PROVIDERS &amp; ADD-ONS</text>

  <!-- Right Card 1: Native LLM Protocols (ji.ai) -->
  <rect x="888" y="106" width="244" height="170" rx="14" fill="{t["card_bg"]}" stroke="{t["card_stroke"]}" stroke-width="1.1" filter="url(#cardShadow)"/>
  <g>
    <rect x="902" y="119" width="44" height="20" rx="6" fill="{t["accent_cyan_bg"]}" stroke="{t["accent_cyan_stroke"]}" stroke-width="1"/>
    <text x="924" y="132.5" text-anchor="middle" font-family="{MONO}" font-size="10" font-weight="700" fill="{t["accent_cyan"]}">ji.ai</text>
    <text x="955" y="133.5" font-family="{SANS}" font-size="13" font-weight="700" fill="{t["text_primary"]}">HTTP/2 SSE</text>

    <!-- Provider Rows (width=216: x=902..1118) -->
    <rect x="902" y="150" width="216" height="29" rx="8" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <circle cx="914" cy="164.5" r="3" fill="{t["accent_cyan"]}"/>
    <text x="924" y="168.5" font-family="{SANS}" font-size="11.5" font-weight="600" fill="{t["text_primary"]}">OpenAI</text>
    <text x="1108" y="168" text-anchor="end" font-family="{MONO}" font-size="9.3" fill="{t["text_muted"]}">Responses · Chat</text>

    <rect x="902" y="186" width="216" height="29" rx="8" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <circle cx="914" cy="200.5" r="3" fill="{t["accent_violet"]}"/>
    <text x="924" y="204.5" font-family="{SANS}" font-size="11.5" font-weight="600" fill="{t["text_primary"]}">Anthropic · Gemini</text>
    <text x="1108" y="204" text-anchor="end" font-family="{MONO}" font-size="9.3" fill="{t["text_muted"]}">Native</text>

    <rect x="902" y="222" width="216" height="29" rx="8" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <circle cx="914" cy="236.5" r="3" fill="{t["accent_emerald"]}"/>
    <text x="924" y="240.5" font-family="{SANS}" font-size="11.5" font-weight="600" fill="{t["text_primary"]}">Compatible</text>
    <text x="1108" y="240" text-anchor="end" font-family="{MONO}" font-size="9.3" fill="{t["text_muted"]}">DeepSeek · vLLM</text>

    <text x="1010" y="266.5" text-anchor="middle" font-family="{MONO}" font-size="9.3" fill="{t["text_muted"]}">Canonical JSON · KV-Cache Stable</text>
  </g>

  <!-- Right Card 2: Optional Modules -->
  <rect x="888" y="290" width="244" height="206" rx="14" fill="{t["card_bg"]}" stroke="{t["card_stroke"]}" stroke-width="1.1" filter="url(#cardShadow)"/>
  <g>
    <text x="902" y="313" font-family="{SANS}" font-size="13" font-weight="700" fill="{t["text_primary"]}">Optional Modules</text>
    <text x="1118" y="312.5" text-anchor="end" font-family="{MONO}" font-size="9.3" fill="{t["text_muted"]}">Zero Coupling</text>

    <!-- Module 1: ji-codemode -->
    <rect x="902" y="324" width="216" height="36" rx="9" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <circle cx="914" cy="336.5" r="3.2" fill="{t["accent_amber"]}"/>
    <text x="924" y="340" font-family="{MONO}" font-size="11" font-weight="700" fill="{t["text_primary"]}">ji-codemode</text>
    <text x="924" y="354" font-family="{MONO}" font-size="9.2" fill="{t["text_muted"]}">GraalJS ES2024 · Promise.all</text>

    <!-- Module 2: ji-workspace & ji-skills -->
    <rect x="902" y="366" width="216" height="36" rx="9" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <circle cx="914" cy="378.5" r="3.2" fill="{t["accent_emerald"]}"/>
    <text x="924" y="382" font-family="{MONO}" font-size="10.2" font-weight="700" fill="{t["text_primary"]}">ji-workspace · ji-skills</text>
    <text x="924" y="396" font-family="{MONO}" font-size="8.6" fill="{t["text_muted"]}">Files · JSONL · AGENTS.md · SKILL.md</text>

    <!-- Module 3: ji-mcp -->
    <rect x="902" y="408" width="216" height="36" rx="9" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <circle cx="914" cy="420.5" r="3.2" fill="{t["accent_cyan"]}"/>
    <text x="924" y="424" font-family="{MONO}" font-size="11" font-weight="700" fill="{t["text_primary"]}">ji-mcp</text>
    <text x="924" y="438" font-family="{MONO}" font-size="9.2" fill="{t["text_muted"]}">Session + Stateless MCP</text>

    <!-- Module 4: ji-eval -->
    <rect x="902" y="450" width="216" height="36" rx="9" fill="{t["chip_bg"]}" stroke="{t["chip_stroke"]}" stroke-width="1"/>
    <circle cx="914" cy="462.5" r="3.2" fill="{t["accent_violet"]}"/>
    <text x="924" y="466" font-family="{MONO}" font-size="11" font-weight="700" fill="{t["text_primary"]}">ji-eval</text>
    <text x="924" y="480" font-family="{MONO}" font-size="9.2" fill="{t["text_muted"]}">VCR Replay · Grader · Eval</text>
  </g>

  <!-- ================= BOTTOM INVARIANT RAIL (x=36..1132, w=1096) ================= -->
  <rect x="36" y="518" width="1096" height="36" rx="10" fill="{t["rail_bg"]}" stroke="{t["rail_stroke"]}" stroke-width="1"/>
  <circle cx="55" cy="536" r="3.5" fill="{t["accent_emerald"]}"/>
  <text x="68" y="540" font-family="{MONO}" font-size="10.5" font-weight="700" fill="{t["accent_emerald"]}">DAG</text>
  <text x="100" y="540" font-family="{MONO}" font-size="10.5" fill="{t["text_primary"]}">ji.ai  -&gt;  ji.core  -&gt;  &#123; ji.session, ji.middleware &#125;</text>

  <line x1="476" y1="527" x2="476" y2="545" stroke="{t["frame_stroke"]}" stroke-width="1"/>
  <text x="496" y="540" font-family="{MONO}" font-size="10.5" fill="{t["text_secondary"]}">8+1 Modules · Zero Split Packages</text>

  <line x1="744" y1="527" x2="744" y2="545" stroke="{t["frame_stroke"]}" stroke-width="1"/>
  <text x="764" y="540" font-family="{MONO}" font-size="10.5" fill="{t["text_secondary"]}">Zero 3rd-Party API Leakage</text>

  <line x1="974" y1="527" x2="974" y2="545" stroke="{t["frame_stroke"]}" stroke-width="1"/>
  <text x="994" y="540" font-family="{MONO}" font-size="10.5" font-weight="600" fill="{t["accent_cyan"]}">Redirect.NEVER</text>
</svg>
'''


def main() -> None:
    for name, theme in THEMES.items():
        out = DOCS_DIR / f"architecture-{name}.svg"
        out.write_text(render(name, theme), encoding="utf-8")
        print(f"Wrote {out} ({out.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
