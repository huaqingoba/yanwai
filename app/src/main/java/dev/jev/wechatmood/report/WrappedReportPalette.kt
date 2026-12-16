package dev.jev.wechatmood.report

/** Shared visual tokens for the wrapped relationship report and other wrapped report pages. */
internal object WrappedReportPalette {
    const val variables = """:root {
    --bg: #0a0a0f;
    --surface: #111118;
    --surface-2: #18181f;
    --border: rgba(255,255,255,0.08);
    --border-hover: rgba(255,255,255,0.16);
    --text: #f5f5fa;
    --text-muted: #aaaabd;
    --text-subtle: #7d7d92;
    --accent-1: #a855f7;
    --accent-2: #ec4899;
    --accent-3: #3b82f6;
    --accent-warm: #f59e0b;
    --grad-love: linear-gradient(135deg, #a855f7, #ec4899);
    --grad-simp: linear-gradient(135deg, #f59e0b, #ef4444);
    --grad-cold: linear-gradient(135deg, #3b82f6, #06b6d4);
    --radius: 16px;
    --radius-sm: 10px;
  }"""

    const val heroGradient = """.hero::before {
    content: '';
    position: absolute;
    inset: 0;
    background:
      radial-gradient(ellipse 60% 50% at 30% 0%, rgba(168,85,247,.18) 0%, transparent 70%),
      radial-gradient(ellipse 60% 50% at 70% 0%, rgba(236,72,153,.18) 0%, transparent 70%);
    pointer-events: none;
  }"""
}
