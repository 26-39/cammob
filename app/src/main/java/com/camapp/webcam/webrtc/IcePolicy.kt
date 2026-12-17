package com.camapp.webcam.webrtc

/**
 * Local-network-only WebRTC ICE enforcement:
 * Strips non-host ICE candidates (srflx, relay, prflx) so zero traffic
 * attempts STUN/TURN or external relays.
 */
object IcePolicy {
    private val TYP_REGEX = Regex("\\btyp\\s+([a-zA-Z0-9]+)")

    fun isHostCandidate(candidateLine: String): Boolean {
        val match = TYP_REGEX.find(candidateLine) ?: return false
        return match.groupValues[1].equals("host", ignoreCase = true)
    }

    fun filterSdpToHostCandidates(sdp: String): String {
        return sdp.split(Regex("\\r\\n|\\n"))
            .filter { line ->
                if (!line.startsWith("a=candidate:")) true else isHostCandidate(line)
            }
            .joinToString("\r\n")
    }

    fun preferH264InSdp(sdp: String): String {
        val lines = sdp.split(Regex("\\r\\n|\\n")).toMutableList()
        val mVideoIdx = lines.indexOfFirst { it.startsWith("m=video ") }
        if (mVideoIdx < 0) return sdp

        val h264Payloads = mutableListOf<String>()
        val rtpmapRegex = Regex("^a=rtpmap:(\\d+)\\s+H264/", RegexOption.IGNORE_CASE)
        for (line in lines) {
            val m = rtpmapRegex.find(line)
            if (m != null) h264Payloads.add(m.groupValues[1])
        }
        if (h264Payloads.isEmpty()) return sdp

        val parts = lines[mVideoIdx].split(" ").toMutableList()
        if (parts.size <= 3) return sdp
        val header = parts.take(3)
        val payloads = parts.drop(3)
        val reordered = h264Payloads.filter { it in payloads } + payloads.filter { it !in h264Payloads }
        lines[mVideoIdx] = (header + reordered).joinToString(" ")
        return lines.joinToString("\r\n")
    }
}
