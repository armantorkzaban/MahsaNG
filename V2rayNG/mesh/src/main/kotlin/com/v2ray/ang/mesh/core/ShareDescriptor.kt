package com.v2ray.ang.mesh.core

/**
 * What a sharing phone announces over Wi-Fi Direct service discovery (DNS-SD TXT record).
 * The proxy itself lives on the group owner's address, which the client learns when it joins.
 */
data class ShareDescriptor(
    val socksPort: Int,
    val httpPort: Int,
    val label: String
) {
    fun toTxt(): Map<String, String> = mapOf(
        KEY_VERSION to VERSION,
        KEY_SOCKS to socksPort.toString(),
        KEY_HTTP to httpPort.toString(),
        KEY_LABEL to label.take(MAX_LABEL)
    )

    companion object {
        /** Neutral service type, so the advert does not name the app. */
        const val SERVICE_TYPE = "_lshare._tcp"
        const val VERSION = "1"
        const val MAX_LABEL = 24

        private const val KEY_VERSION = "v"
        private const val KEY_SOCKS = "s"
        private const val KEY_HTTP = "h"
        private const val KEY_LABEL = "n"

        fun fromTxt(txt: Map<String, String>): ShareDescriptor? {
            if (txt[KEY_VERSION] != VERSION) return null
            val socks = txt[KEY_SOCKS]?.toIntOrNull() ?: return null
            val http = txt[KEY_HTTP]?.toIntOrNull() ?: return null
            if (socks !in 1..65535 || http !in 1..65535) return null
            val label = (txt[KEY_LABEL] ?: "").filter { !it.isISOControl() }.take(MAX_LABEL)
            return ShareDescriptor(socks, http, label)
        }

        /** Wi-Fi join QR payload (the format phone cameras understand). */
        fun wifiQrPayload(ssid: String, passphrase: String): String {
            fun esc(s: String) = s.replace("\\", "\\\\").replace(";", "\\;")
                .replace(",", "\\,").replace(":", "\\:").replace("\"", "\\\"")
            return "WIFI:T:WPA;S:${esc(ssid)};P:${esc(passphrase)};;"
        }
    }
}
