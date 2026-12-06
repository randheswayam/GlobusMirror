// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 TAN GLOBUS AI

package com.randheswayam.airmirror.streaming

interface MediaSender {
    fun start()
    fun sendFrame(data: ByteArray, ptsUs: Long, isKeyFrame: Boolean)
    fun consumeBytesSent(): Long
    fun stop()
}
