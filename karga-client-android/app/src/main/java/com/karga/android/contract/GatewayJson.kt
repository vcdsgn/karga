package com.karga.android.contract

import kotlinx.serialization.json.Json

/**
 * Wire JSON policy for the tui_gateway protocol.
 *
 * - [ignoreUnknownKeys]: Hermes evolves independently of the app; unknown keys
 *   from a newer server must not crash an older client. Strictness in the
 *   *sending* direction is enforced server-side (`additionalProperties: false`,
 *   error 4000 + key path) — we never invent keys.
 * - [explicitNulls] off: optional fields are absent on the wire, not explicit
 *   nulls — mirror that when encoding.
 * - [encodeDefaults] off: defaults were copied from the contract, so omitting
 *   them matches the server's own defaults.
 */
val GatewayJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = false
}
