package win.milmanart.xmusic.offload

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException

/**
 * Portable fake RTC worker process used by [RtcWorkerProcessTest]. It speaks the real framed protocol over
 * stdin/stdout, so the desktop proxy's [StdioRtcWorkerProcess] framing, pipe termination, timeout, retry and
 * malformed-frame paths are exercised end to end without libdatachannel. Modes:
 * normal/open, ignore-hello, exit-on-hello, malformed, stubborn.
 */
fun main(args: Array<String>) {
    val mode = args.firstOrNull() ?: "normal"
    val input = DataInputStream(BufferedInputStream(System.`in`))
    val output = DataOutputStream(BufferedOutputStream(System.out))

    fun send(frame: RtcFrame) {
        val body = RtcWire.encode(frame)
        output.writeInt(body.size)
        output.write(body)
        output.flush()
    }

    while (true) {
        val len = try {
            input.readInt()
        } catch (_: EOFException) {
            if (mode == "stubborn") {
                try {
                    Thread.sleep(60_000)
                } catch (_: InterruptedException) {
                    // Exit promptly if interrupted.
                }
            }
            return
        } catch (_: IOException) {
            return
        }
        if (len !in 1..RTC_MAX_FRAME_BODY) return
        val body = ByteArray(len)
        try {
            input.readFully(body)
        } catch (_: IOException) {
            return
        }
        val frame = try {
            RtcWire.decode(body)
        } catch (_: IllegalArgumentException) {
            return
        }
        when (frame) {
            is RtcFrame.Hello -> when (mode) {
                "ignore-hello" -> Unit
                "exit-on-hello" -> return
                "malformed" -> {
                    output.writeInt(1)
                    output.write(0x7F)
                    output.flush()
                    return
                }
                "stubborn" -> {
                    send(acceptedFrame(frame))
                    try {
                        Thread.sleep(60_000)
                    } catch (_: InterruptedException) {
                        // Exit promptly if interrupted.
                    }
                    return
                }
                else -> send(acceptedFrame(frame))
            }
            RtcFrame.Offer -> {
                send(RtcFrame.State(LinkState.CONNECTING))
                send(RtcFrame.SdpOffer(sdpWithCandidates("offer")))
                send(RtcFrame.LocalIce("candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host", "0", 0))
                send(RtcFrame.LocalIce("candidate:2 1 udp 1686052607 203.0.113.5 50001 typ srflx", "0", 0))
                send(RtcFrame.LocalIceEnd)
            }
            is RtcFrame.AcceptOffer -> {
                send(RtcFrame.State(LinkState.CONNECTING))
                send(RtcFrame.SdpAnswer(sdpWithCandidates("answer")))
                send(RtcFrame.LocalIce("candidate:1 1 udp 2130706431 192.168.1.5 51000 typ host", "0", 0))
                send(RtcFrame.LocalIceEnd)
            }
            is RtcFrame.ApplyAnswer -> {
                if (mode == "open") send(RtcFrame.State(LinkState.OPEN))
            }
            is RtcFrame.AddRemoteIce -> Unit
            is RtcFrame.XaData -> {
                send(RtcFrame.XaData(frame.bytes))
                send(RtcFrame.XaResult(accepted = true, buffered = 0))
            }
            is RtcFrame.XcText -> send(RtcFrame.XcText("echo:${frame.text}"))
            RtcFrame.Close -> {
                send(RtcFrame.State(LinkState.CLOSED))
                return
            }
            else -> Unit
        }
    }
}
