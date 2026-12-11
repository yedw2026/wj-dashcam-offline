package com.wj.dashcam;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * v1.6.5：底层 H.264/AAC 编码器。
 *
 * 为什么不用 MediaRecorder：
 *   华为/荣耀 ROM 在 VideoSource.SURFACE 模式下会忽略 setVideoEncodingBitRate()，
 *   把码率锁在硬件默认档（实测 720p 仍 36 Mbps，16 秒 70 MB）。
 *   MediaCodec 的 KEY_BIT_RATE 走的是 Codec 配置层（ACodec → OMX），
 *   厂商无法用录像策略覆盖，码率可真正锁在设定值。
 *
 * 输出：标准 MP4（avc1 + 可选 mp4a），旋转写 tkhd，供现有 VideoProbe 自检。
 */
public class Mp4Encoder {
    private static final String TAG = "DashEnc";
    private static final long TIMEOUT_US = 100_000L;      // 100ms
    private static final int AUDIO_RATE = 44_100;
    private static final int AAC_FRAME = 1024;

    private final String path;
    private final int width, height, fps, bitrate, rotation;
    private volatile boolean withAudio;   // 音频彻底失败时降级为 false，避免等音轨死锁

    private MediaCodec videoCodec;
    private MediaCodec audioCodec;
    private MediaMuxer muxer;
    private AudioRecord audioRecord;
    private Surface inputSurface;

    private int videoTrack = -1;
    private int audioTrack = -1;
    private volatile boolean running = false;
    private volatile boolean muxerStarted = false;
    private final Object lock = new Object();

    private Thread videoThread;
    private Thread audioThread;
    private long baseUs = -1;
    private String lastError = "";

    public Mp4Encoder(String path, int width, int height, int fps,
                      int bitrate, int rotation, boolean withAudio) {
        this.path = path;
        this.width = width;
        this.height = height;
        this.fps = fps > 0 ? fps : 30;
        this.bitrate = bitrate;
        this.rotation = rotation;
        this.withAudio = withAudio;
    }

    public String error() { return lastError; }

    /** 返回给 Camera2 作为 CaptureRequest target 的 Surface。 */
    public Surface start() throws IOException {
        MediaFormat vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        vf.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        vf.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        vf.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        vf.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        // CBR：杜绝厂商「恒定质量」模式把码率顶到硬件默认档
        vf.setInteger(MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);

        videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            videoCodec.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Exception e) {
            // 个别编码器不支持 CBR，退回去用默认 VBR + KEY_BIT_RATE
            vf.setInteger(MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            try { videoCodec.reset(); } catch (Exception ignored) { }
            videoCodec.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        inputSurface = videoCodec.createInputSurface();

        muxer = new MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        muxer.setOrientationHint(rotation);

        if (withAudio) {
            try {
                setupAudio();
            } catch (Exception e) {
                // 音频不可用不能拖垮录像：降级为纯视频，同时放开 muxer 的等音轨条件
                lastError = "音频降级为纯视频: " + e.getMessage();
                audioCodec = null;
                audioTrack = -1;
                withAudio = false;
            }
        }

        baseUs = System.nanoTime() / 1000L;
        running = true;
        videoCodec.start();
        videoThread = new Thread(this::drainVideo, "dashcam-enc-video");
        videoThread.start();

        if (withAudio && audioCodec != null) {
            audioCodec.start();
            audioThread = new Thread(this::captureAudio, "dashcam-enc-audio");
            audioThread.start();
        }
        return inputSurface;
    }

    private void setupAudio() throws IOException {
        MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,
                AUDIO_RATE, 1);
        af.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        af.setInteger(MediaFormat.KEY_BIT_RATE, 64_000);
        audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        audioCodec.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);

        // ★ v1.7.4：绝不能在此 addTrack。configure() 后、start() 前 getOutputFormat()
        // 尚未生成 CSD（esds/AudioSpecificConfig），MediaMuxer 会建出没有 stsd 的空轨，
        // 之后写进去的 AAC 样本无法被识别（实测 soun 轨无 stsd、样本 0）。
        // 正确时机：audioCodec.start() 后收到 INFO_OUTPUT_FORMAT_CHANGED，
        // 在 captureAudio() 中用 getOutputFormat() 的真实格式 addTrack。

        int min = AudioRecord.getMinBufferSize(AUDIO_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int buf = Math.max(min, AUDIO_RATE);
        audioRecord = new AudioRecord(MediaRecorder.AudioSource.MIC, AUDIO_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buf);
    }

    /**
     * 音频彻底失败时降级纯视频：必须在持锁状态下放开 muxer 的等音轨条件，
     * 否则视频轨虽就绪，muxer 却永远不 start，重演 0 字节。
     * 调用时可能已持有 lock（captureAudio 内），用同步块可重入，安全。
     */
    private void degradeToVideoOnly() {
        synchronized (lock) {
            withAudio = false;
            audioTrack = -1;
            maybeStartMuxer();
        }
    }

    /**
     * v1.7.2 死锁修复：旧版 drainVideo 先 await(muxerReady)，而 muxerReady 又要等
     * videoTrack>=0，videoTrack 又只能由 drainVideo 处理 format-changed 得到，
     * 三者互相等待 → 编码帧从未写出 → MP4 0 字节（字幕/CSV 独立路径所以正常）。
     * 改为：任一轨道 format 就绪就在此 addTrack；两轨就绪即 start，不用 latch。
     * 本方法调用方必须持有 lock。
     */
    private void maybeStartMuxer() {
        if (muxerStarted || muxer == null) return;
        if (videoTrack < 0 || (withAudio && audioTrack < 0)) return;
        try {
            muxer.start();
            muxerStarted = true;
        } catch (Exception e) {
            lastError = "封装器启动失败: " + e.getMessage();
        }
    }

    private void drainVideo() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean eos = false;
        boolean endSignaled = false;
        try {
            while (!eos) {
                if (videoCodec == null) break;
                int idx = videoCodec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized (lock) {
                        if (videoTrack < 0) {
                            videoTrack = muxer.addTrack(videoCodec.getOutputFormat());
                            maybeStartMuxer();   // 音频轨未就绪也能先启，见下方说明
                        }
                    }
                } else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!running && !endSignaled) {
                        // 已请求停止且无新帧，主动发 EOS 结束；只发一次，避免重复调用异常
                        try { videoCodec.signalEndOfInputStream(); }
                        catch (Exception ignored) { }
                        endSignaled = true;
                    }
                    continue;
                } else if (idx >= 0) {
                    ByteBuffer buf = videoCodec.getOutputBuffer(idx);
                    if (buf != null && info.size > 0 && muxerStarted) {
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            buf.position(info.offset);
                            buf.limit(info.offset + info.size);
                            long pts = Math.max(0L, info.presentationTimeUs - baseUs);
                            info.presentationTimeUs = pts;
                            synchronized (lock) {
                                try { muxer.writeSampleData(videoTrack, buf, info); }
                                catch (Exception ignored) { }
                            }
                        }
                    }
                    eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    videoCodec.releaseOutputBuffer(idx, false);
                }
            }
        } catch (Exception e) {
            lastError = "视频编码线程: " + e.getMessage();
        }
    }

    /**
     * v1.7.3 修复：旧版把 AAC 的 drain 全部放在 while(running) 结束之后，
     * 录制中编码器输出缓冲很快填满 → dequeueInputBuffer 一直 <0 → 实际一包音频
     * 都没写进 MP4（实测 soun 轨样本数=0）。改为边录边 drain，输出腾空后输入
     * 才能持续；停止时送 EOS 后再把尾部 AAC 包排净。
     */
    private void captureAudio() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long frameIndex = 0;
        boolean eosSent = false;
        boolean eos = false;
        try {
            if (audioRecord == null || audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                lastError = "麦克风初始化失败，降级纯视频";
                degradeToVideoOnly();
                return;
            }
            audioRecord.startRecording();
            byte[] pcm = new byte[AAC_FRAME * 2];

            while (!eos) {
                // ① 每轮先排空编码器输出，避免输出缓冲满导致的输入饥饿
                int out = audioCodec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // ★ v1.7.4：此时 getOutputFormat() 才含完整 CSD，用它建立音轨
                    synchronized (lock) {
                        if (audioTrack < 0 && muxer != null) {
                            try {
                                audioTrack = muxer.addTrack(audioCodec.getOutputFormat());
                            } catch (Exception e) {
                                lastError = "音轨添加失败: " + e.getMessage();
                                // 音轨建不起来 → 降级纯视频，避免 muxer 永远等音轨
                                withAudio = false;
                                audioTrack = -1;
                            }
                        }
                        maybeStartMuxer();
                    }
                } else if (out >= 0) {
                    ByteBuffer outBuf = audioCodec.getOutputBuffer(out);
                    if (outBuf != null && info.size > 0 && muxerStarted
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        synchronized (lock) {
                            try { muxer.writeSampleData(audioTrack, outBuf, info); }
                            catch (Exception ignored) { }
                        }
                    }
                    eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    audioCodec.releaseOutputBuffer(out, false);
                }

                if (eos) break;

                // ② 继续喂 PCM；停止后只送一次 EOS
                if (running) {
                    int n = audioRecord.read(pcm, 0, pcm.length);
                    if (n > 0) {
                        int idx = audioCodec.dequeueInputBuffer(TIMEOUT_US);
                        if (idx >= 0) {
                            ByteBuffer bb = audioCodec.getInputBuffer(idx);
                            if (bb != null) {
                                bb.clear();
                                bb.put(pcm, 0, n);
                                long pts = frameIndex * AAC_FRAME * 1_000_000L / AUDIO_RATE;
                                frameIndex++;
                                audioCodec.queueInputBuffer(idx, 0, n, pts, 0);
                            }
                        }
                    } else if (n < 0) {
                        lastError = "麦克风读取失败 " + n;
                        degradeToVideoOnly();
                        break;
                    }
                } else if (!eosSent) {
                    int idx = audioCodec.dequeueInputBuffer(TIMEOUT_US);
                    if (idx >= 0) {
                        long pts = frameIndex * AAC_FRAME * 1_000_000L / AUDIO_RATE;
                        audioCodec.queueInputBuffer(idx, 0, 0, pts,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eosSent = true;
                    }
                }
            }
        } catch (Exception e) {
            lastError = "音频编码线程: " + e.getMessage();
        } finally {
            try { if (audioRecord != null) audioRecord.stop(); } catch (Exception ignored) { }
            try { if (audioRecord != null) audioRecord.release(); } catch (Exception ignored) { }
            audioRecord = null;
        }
    }

    /** 必须先停止相机预览（releaseCamera 流程中调用），再调用本方法。 */
    public void stop() {
        running = false;
        if (videoCodec != null) {
            try { videoCodec.signalEndOfInputStream(); } catch (Exception ignored) { }
        }
        join(videoThread);
        join(audioThread);
        synchronized (lock) {
            if (muxerStarted) {
                try { muxer.stop(); } catch (Exception ignored) { }
                muxerStarted = false;
            }
            try { if (muxer != null) muxer.release(); } catch (Exception ignored) { }
            muxer = null;
        }
        try { if (videoCodec != null) { videoCodec.stop(); videoCodec.release(); } } catch (Exception ignored) { }
        try { if (audioCodec != null) { audioCodec.stop(); audioCodec.release(); } } catch (Exception ignored) { }
        try { if (inputSurface != null) inputSurface.release(); } catch (Exception ignored) { }
        videoCodec = null;
        audioCodec = null;
        inputSurface = null;
    }

    private static void join(Thread t) {
        if (t == null) return;
        try { t.join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
