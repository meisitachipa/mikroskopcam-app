package com.mikroskopcam.app

import android.graphics.Bitmap
import java.nio.ByteBuffer

interface UvcStreamListener {
    fun onNativeFrame(streamId: Int, formatType: Int, byteLength: Int)
    fun onNativeDisconnected(streamId: Int)
}

object UvcNative {
    const val FMT_MJPEG = 0
    const val FMT_YUY2 = 1
    const val FMT_NV12 = 2
    const val FMT_UYVY = 3

    init {
        System.loadLibrary("mikroskop_uvc")
    }

    @JvmStatic
    external fun nativePrepareInterfaces(fd: Int, vcIntf: Int, vsIntf: Int): Int

    @JvmStatic
    external fun nativeReleaseInterfaces(fd: Int, vcIntf: Int, vsIntf: Int)

    @JvmStatic
    external fun nativeControlTransfer(
        fd: Int,
        reqType: Int,
        req: Int,
        value: Int,
        index: Int,
        buf: ByteArray?,
        len: Int,
        timeoutMs: Int
    ): Int

    @JvmStatic
    external fun nativeStartStream(
        streamId: Int,
        fd: Int,
        vsIntf: Int,
        altSetting: Int,
        epAddr: Int,
        maxPacketSize: Int,
        isBulk: Boolean,
        formatType: Int,
        width: Int,
        height: Int,
        outBuffer: ByteBuffer,
        listener: UvcStreamListener
    ): Int

    @JvmStatic
    external fun nativeStopStream()

    @JvmStatic
    external fun nativeSharpenBitmap(bitmap: Bitmap, strength: Int)

    @JvmStatic
    external fun nativeCalibrateOpticalBitmap(
        bitmap: Bitmap,
        antiRedPercent: Int,
        saturationPercent: Int,
        dehazeLevel: Int
    )

    @JvmStatic
    external fun nativeProcessMbrThermal(
        bitmap: Bitmap,
        resetBaseline: Boolean,
        sensitivityPercent: Int,
        outInfo: FloatArray
    )

    @JvmStatic
    external fun nativeBitmapToYuv420Planes(
        bitmap: Bitmap,
        yBuf: ByteBuffer,
        yRowStride: Int,
        uBuf: ByteBuffer,
        vBuf: ByteBuffer,
        uvRowStride: Int,
        uvPixelStride: Int,
        width: Int,
        height: Int,
        mirrorX: Boolean
    ): Int
}
