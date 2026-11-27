package com.karga.android.debug

import androidx.activity.ComponentActivity

/**
 * D1/D2 visual tests (Roborazzi): an empty ComponentActivity host. The test
 * rule replaces its content with a single Figma frame render. No demo
 * threads, no runtime binding — deliberately inert.
 */
class FrameHostActivity : ComponentActivity()
