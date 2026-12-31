package org.hirmos.android

import java.net.InetAddress
import mockwebserver3.MockWebServer

// Android can lose its resolver during a radio handoff. These fixtures never need DNS.
internal fun MockWebServer.startLoopback() = start(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0)

internal val MockWebServer.loopbackUrl: String get() = "http://127.0.0.1:$port/"
