package com.karga.android

import androidx.core.content.FileProvider

/**
 * Android's file provider parses its roots once per process, from the data folder of whichever test asked first.
 * Robolectric gives every test method a data folder of its own, so in a test that runs later in the same worker the
 * file it shares lies outside the roots the provider kept, and `getUriForFile` fails. Every test that shares a file
 * through the provider forgets the roots before it starts.
 */
object FileProviderRoots {
    fun forget() {
        val roots = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }.get(null) as MutableMap<*, *>
        roots.clear()
    }
}
