#include <jni.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

extern "C" {
#include <chromaprint.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/channel_layout.h>
#include <libavutil/dict.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>
}

#include "log.h"

namespace {

std::atomic<int64_t> g_active_job_id{0};

struct FdReader {
    int fd;
    int64_t pos;
    int64_t size;
    int64_t job_id;
};

bool is_cancelled(int64_t job_id) {
    return job_id != 0 && g_active_job_id.load(std::memory_order_relaxed) != job_id;
}

int interrupt_cb(void *opaque) {
    auto *reader = static_cast<FdReader *>(opaque);
    return (reader && is_cancelled(reader->job_id)) ? 1 : 0;
}

int read_packet_cb(void *opaque, uint8_t *buf, int buf_size) {
    auto *r = static_cast<FdReader *>(opaque);
    if (!r || is_cancelled(r->job_id))
        return AVERROR_EXIT;
    ssize_t n = pread(r->fd, buf, static_cast<size_t>(buf_size), static_cast<off_t>(r->pos));
    if (n < 0)
        return AVERROR(errno);
    if (n == 0)
        return AVERROR_EOF;
    r->pos += n;
    return static_cast<int>(n);
}

int64_t seek_cb(void *opaque, int64_t offset, int whence) {
    auto *r = static_cast<FdReader *>(opaque);
    if (!r)
        return AVERROR(EINVAL);
    if (whence == AVSEEK_SIZE)
        return r->size;
    int64_t target = 0;
    int base = whence & ~AVSEEK_FORCE;
    if (base == SEEK_SET)
        target = offset;
    else if (base == SEEK_CUR)
        target = r->pos + offset;
    else if (base == SEEK_END)
        target = r->size + offset;
    else
        return AVERROR(EINVAL);
    if (target < 0)
        target = 0;
    if (r->size >= 0 && target > r->size)
        target = r->size;
    r->pos = target;
    return r->pos;
}

struct ScopedFormat {
    AVFormatContext *fmt = nullptr;
    AVIOContext *avio = nullptr;
    FdReader reader{-1, 0, -1, 0};

    bool open(int fd, int64_t job_id) {
        struct stat st{};
        if (fstat(fd, &st) != 0)
            return false;
        reader.fd = fd;
        reader.pos = 0;
        reader.size = static_cast<int64_t>(st.st_size);
        reader.job_id = job_id;

        constexpr int kBufSize = 32768;
        auto *buf = static_cast<uint8_t *>(av_malloc(kBufSize));
        if (!buf)
            return false;

        avio = avio_alloc_context(buf, kBufSize, 0, &reader, read_packet_cb, nullptr, seek_cb);
        if (!avio) {
            av_free(buf);
            return false;
        }

        fmt = avformat_alloc_context();
        if (!fmt)
            return false;
        fmt->pb = avio;
        fmt->flags |= AVFMT_FLAG_CUSTOM_IO;
        fmt->interrupt_callback.callback = interrupt_cb;
        fmt->interrupt_callback.opaque = &reader;

        if (avformat_open_input(&fmt, nullptr, nullptr, nullptr) < 0) {
            fmt = nullptr; // avformat_open_input frees fmt on failure
            return false;
        }
        if (avformat_find_stream_info(fmt, nullptr) < 0)
            return false;
        return !is_cancelled(job_id);
    }

    ~ScopedFormat() {
        if (fmt)
            avformat_close_input(&fmt);
        if (avio) {
            av_freep(&avio->buffer);
            avio_context_free(&avio);
        }
    }
};

std::string to_lower_ascii(const char *s) {
    if (!s)
        return {};
    std::string out(s);
    for (char &c : out)
        c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return out;
}

bool is_signs_or_forced(const AVStream *st) {
    if (st->disposition & AV_DISPOSITION_FORCED)
        return true;
    const AVDictionaryEntry *e = av_dict_get(st->metadata, "title", nullptr, AV_DICT_IGNORE_SUFFIX);
    if (!e || !e->value || !e->value[0])
        return false;
    std::string title = to_lower_ascii(e->value);
    if (title.find("dialog") != std::string::npos || title.find("full") != std::string::npos)
        return false;
    return title.find("sign") != std::string::npos ||
           title.find("song") != std::string::npos ||
           title.find("forced") != std::string::npos ||
           title.find("lyric") != std::string::npos;
}

bool stream_matches_lang(const AVStream *st, const std::vector<std::string> &codes) {
    const AVDictionaryEntry *e = av_dict_get(st->metadata, "language", nullptr, AV_DICT_IGNORE_SUFFIX);
    if (!e || !e->value || !e->value[0])
        return false;
    std::string raw = to_lower_ascii(e->value);
    for (const auto &c : codes) {
        if (raw == c)
            return true;
        if (raw.size() > c.size() && raw.compare(0, c.size(), c) == 0 && raw[c.size()] == '-')
            return true;
    }
    return false;
}

// Mirrors sub_guard.py:is_dialogue()
bool is_dialogue_text(const std::string &raw) {
    if (raw.empty())
        return false;
    // Strip ASS override tags {\...} and HTML tags <...>
    std::string clean;
    clean.reserve(raw.size());
    bool in_brace = false;
    bool in_angle = false;
    for (size_t i = 0; i < raw.size(); i++) {
        char c = raw[i];
        if (!in_angle && c == '{' && i + 1 < raw.size() && raw[i + 1] == '\\') {
            in_brace = true;
            continue;
        }
        if (in_brace) {
            if (c == '}')
                in_brace = false;
            continue;
        }
        if (c == '<') {
            in_angle = true;
            continue;
        }
        if (in_angle) {
            if (c == '>')
                in_angle = false;
            continue;
        }
        if (c == '\\' && i + 1 < raw.size() && (raw[i + 1] == 'N' || raw[i + 1] == 'n')) {
            clean.push_back(' ');
            i++;
            continue;
        }
        clean.push_back(c);
    }
    // Reject music symbols ♪ (E2 99 AA) and ♫ (E2 99 AB)
    if (clean.find("\xE2\x99\xAA") != std::string::npos ||
        clean.find("\xE2\x99\xAB") != std::string::npos)
        return false;

    // Remove [sfx] and (sfx) and check for ASCII alphanumeric
    bool in_bracket = false;
    bool in_paren = false;
    for (unsigned char c : clean) {
        if (c == '[') { in_bracket = true; continue; }
        if (c == ']') { in_bracket = false; continue; }
        if (c == '(') { in_paren = true; continue; }
        if (c == ')') { in_paren = false; continue; }
        if (!in_bracket && !in_paren && std::isalnum(c))
            return true;
    }
    return false;
}

// Extract text payload after 8 commas in an ASS event rect string.
std::string extract_ass_rect_text(const char *ass) {
    if (!ass)
        return {};
    const char *p = ass;
    int commas = 0;
    while (*p && commas < 8) {
        if (*p == ',')
            commas++;
        p++;
    }
    return commas == 8 ? std::string(p) : std::string(ass);
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_is_xyz_mpv_assist_NativeMediaAssist_nativeSetActiveJob(JNIEnv *, jclass, jlong job_id) {
    g_active_job_id.store(static_cast<int64_t>(job_id), std::memory_order_relaxed);
}

JNIEXPORT jdouble JNICALL
Java_is_xyz_mpv_assist_NativeMediaAssist_nativeProbeDuration(JNIEnv *, jclass, jint fd, jlong job_id) {
    ScopedFormat sf;
    if (!sf.open(fd, static_cast<int64_t>(job_id)))
        return -1.0;
    if (sf.fmt->duration == AV_NOPTS_VALUE || sf.fmt->duration <= 0)
        return -1.0;
    return static_cast<double>(sf.fmt->duration) / static_cast<double>(AV_TIME_BASE);
}

JNIEXPORT jintArray JNICALL
Java_is_xyz_mpv_assist_NativeMediaAssist_nativeFingerprintAudio(
    JNIEnv *env, jclass, jint fd, jdouble start_sec, jdouble length_sec, jlong job_id)
{
    const int64_t jid = static_cast<int64_t>(job_id);
    if (length_sec <= 0.0 || is_cancelled(jid))
        return nullptr;

    ScopedFormat sf;
    if (!sf.open(fd, jid))
        return nullptr;

    int audio_idx = av_find_best_stream(sf.fmt, AVMEDIA_TYPE_AUDIO, -1, -1, nullptr, 0);
    if (audio_idx < 0)
        return nullptr;

    AVStream *st = sf.fmt->streams[audio_idx];
    const AVCodec *codec = avcodec_find_decoder(st->codecpar->codec_id);
    if (!codec)
        return nullptr;

    AVCodecContext *dec = avcodec_alloc_context3(codec);
    if (!dec)
        return nullptr;

    if (avcodec_parameters_to_context(dec, st->codecpar) < 0 ||
        avcodec_open2(dec, codec, nullptr) < 0) {
        avcodec_free_context(&dec);
        return nullptr;
    }

    constexpr int kOutRate = 11025;
    AVChannelLayout out_layout = AV_CHANNEL_LAYOUT_MONO;
    SwrContext *swr = nullptr;
    if (swr_alloc_set_opts2(&swr, &out_layout, AV_SAMPLE_FMT_S16, kOutRate,
                            &dec->ch_layout, dec->sample_fmt, dec->sample_rate, 0, nullptr) < 0 ||
        swr_init(swr) < 0) {
        if (swr)
            swr_free(&swr);
        avcodec_free_context(&dec);
        return nullptr;
    }

    if (start_sec > 0.0) {
        int64_t seek_ts = static_cast<int64_t>(start_sec * AV_TIME_BASE);
        av_seek_frame(sf.fmt, -1, seek_ts, AVSEEK_FLAG_BACKWARD);
        avcodec_flush_buffers(dec);
    }

    ChromaprintContext *cp = chromaprint_new(CHROMAPRINT_ALGORITHM_DEFAULT);
    if (!cp || !chromaprint_start(cp, kOutRate, 1)) {
        if (cp)
            chromaprint_free(cp);
        swr_free(&swr);
        avcodec_free_context(&dec);
        return nullptr;
    }

    AVPacket *pkt = av_packet_alloc();
    AVFrame *frame = av_frame_alloc();
    std::vector<int16_t> out_buf(16384);

    const double end_sec = start_sec + length_sec;
    const int64_t max_samples = static_cast<int64_t>(std::ceil(length_sec * kOutRate));
    int64_t fed_samples = 0;
    const double tb = av_q2d(st->time_base);

    auto feed_frame = [&](AVFrame *f) -> bool {
        if (is_cancelled(jid))
            return false;
        double pts_sec = (f->best_effort_timestamp != AV_NOPTS_VALUE)
                             ? static_cast<double>(f->best_effort_timestamp) * tb
                             : -1.0;
        if (pts_sec >= 0.0 && pts_sec + (static_cast<double>(f->nb_samples) / dec->sample_rate) < start_sec)
            return true;

        int max_out = swr_get_out_samples(swr, f->nb_samples);
        if (max_out <= 0)
            return true;
        if (static_cast<size_t>(max_out) > out_buf.size())
            out_buf.resize(static_cast<size_t>(max_out));

        uint8_t *dst_planes[1] = { reinterpret_cast<uint8_t *>(out_buf.data()) };
        int converted = swr_convert(swr, dst_planes, max_out,
                                    const_cast<const uint8_t **>(f->extended_data), f->nb_samples);
        if (converted <= 0)
            return true;

        int offset = 0;
        if (pts_sec >= 0.0 && pts_sec < start_sec) {
            int skip = static_cast<int>((start_sec - pts_sec) * kOutRate);
            if (skip >= converted)
                return true;
            if (skip > 0)
                offset = skip;
        }

        int count = converted - offset;
        if (fed_samples + count > max_samples)
            count = static_cast<int>(max_samples - fed_samples);
        if (count > 0) {
            if (!chromaprint_feed(cp, out_buf.data() + offset, count))
                return false;
            fed_samples += count;
        }
        return fed_samples < max_samples;
    };

    bool ok = true;
    while (ok && !is_cancelled(jid) && av_read_frame(sf.fmt, pkt) >= 0) {
        if (pkt->stream_index == audio_idx) {
            if (pkt->pts != AV_NOPTS_VALUE && static_cast<double>(pkt->pts) * tb > end_sec + 1.0) {
                av_packet_unref(pkt);
                break;
            }
            if (avcodec_send_packet(dec, pkt) >= 0) {
                while (avcodec_receive_frame(dec, frame) >= 0) {
                    ok = feed_frame(frame);
                    av_frame_unref(frame);
                    if (!ok)
                        break;
                }
            }
        }
        av_packet_unref(pkt);
    }

    if (ok && !is_cancelled(jid) && fed_samples < max_samples) {
        avcodec_send_packet(dec, nullptr);
        while (avcodec_receive_frame(dec, frame) >= 0) {
            ok = feed_frame(frame);
            av_frame_unref(frame);
            if (!ok)
                break;
        }
    }

    jintArray result = nullptr;
    if (!is_cancelled(jid) && fed_samples > 0 && chromaprint_finish(cp)) {
        uint32_t *raw_fp = nullptr;
        int fp_size = 0;
        if (chromaprint_get_raw_fingerprint(cp, &raw_fp, &fp_size) && raw_fp && fp_size > 0) {
            result = env->NewIntArray(fp_size);
            if (result) {
                env->SetIntArrayRegion(result, 0, fp_size, reinterpret_cast<const jint *>(raw_fp));
            }
            chromaprint_dealloc(raw_fp);
        }
    }

    av_frame_free(&frame);
    av_packet_free(&pkt);
    chromaprint_free(cp);
    swr_free(&swr);
    avcodec_free_context(&dec);
    return result;
}

JNIEXPORT jobjectArray JNICALL
Java_is_xyz_mpv_assist_NativeMediaAssist_nativeExtractSubReferenceWindows(
    JNIEnv *env, jclass, jint fd, jobjectArray jlang_codes, jlong job_id)
{
    const int64_t jid = static_cast<int64_t>(job_id);
    if (is_cancelled(jid))
        return nullptr;

    std::vector<std::string> codes;
    if (jlang_codes) {
        jsize n = env->GetArrayLength(jlang_codes);
        for (jsize i = 0; i < n; i++) {
            auto js = static_cast<jstring>(env->GetObjectArrayElement(jlang_codes, i));
            if (js) {
                const char *utf = env->GetStringUTFChars(js, nullptr);
                if (utf) {
                    codes.push_back(to_lower_ascii(utf));
                    env->ReleaseStringUTFChars(js, utf);
                }
                env->DeleteLocalRef(js);
            }
        }
    }

    ScopedFormat sf;
    if (!sf.open(fd, jid))
        return nullptr;

    int ref_idx = -1;
    for (unsigned int i = 0; i < sf.fmt->nb_streams; i++) {
        AVStream *st = sf.fmt->streams[i];
        if (st->codecpar->codec_type != AVMEDIA_TYPE_SUBTITLE)
            continue;
        if (!stream_matches_lang(st, codes))
            continue;
        if (is_signs_or_forced(st))
            continue;
        ref_idx = static_cast<int>(i);
        break;
    }
    if (ref_idx < 0)
        return nullptr;

    AVStream *st = sf.fmt->streams[ref_idx];
    const int min_size = (st->codecpar->codec_id == AV_CODEC_ID_HDMV_PGS_SUBTITLE) ? 300 : 0;
    const double duration = (sf.fmt->duration != AV_NOPTS_VALUE && sf.fmt->duration > 0)
                                ? static_cast<double>(sf.fmt->duration) / static_cast<double>(AV_TIME_BASE)
                                : 0.0;
    const double tb = av_q2d(st->time_base);

    AVPacket *pkt = av_packet_alloc();
    auto sample_interval = [&](double start_s, double end_s, bool do_seek) -> std::vector<double> {
        std::vector<double> pts;
        if (do_seek) {
            int64_t ts = static_cast<int64_t>(start_s * AV_TIME_BASE);
            av_seek_frame(sf.fmt, -1, ts, AVSEEK_FLAG_BACKWARD);
        }
        while (!is_cancelled(jid) && av_read_frame(sf.fmt, pkt) >= 0) {
            if (pkt->stream_index == ref_idx && pkt->pts != AV_NOPTS_VALUE) {
                double t = static_cast<double>(pkt->pts) * tb;
                if (do_seek && t > end_s) {
                    av_packet_unref(pkt);
                    break;
                }
                if ((!do_seek || t >= start_s) && pkt->size > min_size)
                    pts.push_back(t);
            }
            av_packet_unref(pkt);
        }
        std::sort(pts.begin(), pts.end());
        pts.erase(std::unique(pts.begin(), pts.end()), pts.end());
        return pts;
    };

    std::vector<std::vector<double>> windows;
    if (duration < 250.0) {
        auto pts = sample_interval(0.0, duration, false);
        if (pts.size() >= 15)
            windows.push_back(std::move(pts));
    } else {
        const double fracs[5] = {0.06, 0.28, 0.50, 0.72, 0.90};
        size_t total = 0;
        for (double f : fracs) {
            if (is_cancelled(jid))
                break;
            double s = std::floor(duration * f);
            auto w = sample_interval(s, s + 45.0, true);
            if (w.size() >= 3) {
                total += w.size();
                windows.push_back(std::move(w));
            }
        }
        if (windows.size() < 2 || total < 15)
            windows.clear();
    }

    av_packet_free(&pkt);
    if (is_cancelled(jid) || windows.empty())
        return nullptr;

    jclass dbl_arr_cls = env->FindClass("[D");
    if (!dbl_arr_cls)
        return nullptr;
    jobjectArray out = env->NewObjectArray(static_cast<jsize>(windows.size()), dbl_arr_cls, nullptr);
    env->DeleteLocalRef(dbl_arr_cls);
    if (!out)
        return nullptr;

    for (size_t i = 0; i < windows.size(); i++) {
        jdoubleArray row = env->NewDoubleArray(static_cast<jsize>(windows[i].size()));
        if (row) {
            env->SetDoubleArrayRegion(row, 0, static_cast<jsize>(windows[i].size()), windows[i].data());
            env->SetObjectArrayElement(out, static_cast<jsize>(i), row);
            env->DeleteLocalRef(row);
        }
    }
    return out;
}

JNIEXPORT jdoubleArray JNICALL
Java_is_xyz_mpv_assist_NativeMediaAssist_nativeExtractEmbeddedSubCues(
    JNIEnv *env, jclass, jint fd, jint stream_index, jdouble win_start, jdouble win_end, jlong job_id)
{
    const int64_t jid = static_cast<int64_t>(job_id);
    if (stream_index < 0 || win_end <= win_start || is_cancelled(jid))
        return nullptr;

    ScopedFormat sf;
    if (!sf.open(fd, jid))
        return nullptr;

    if (static_cast<unsigned int>(stream_index) >= sf.fmt->nb_streams)
        return nullptr;

    AVStream *st = sf.fmt->streams[stream_index];
    if (st->codecpar->codec_type != AVMEDIA_TYPE_SUBTITLE)
        return nullptr;

    const AVCodec *codec = avcodec_find_decoder(st->codecpar->codec_id);
    if (!codec)
        return nullptr;

    AVCodecContext *dec = avcodec_alloc_context3(codec);
    if (!dec)
        return nullptr;

    if (avcodec_parameters_to_context(dec, st->codecpar) < 0 ||
        avcodec_open2(dec, codec, nullptr) < 0) {
        avcodec_free_context(&dec);
        return nullptr;
    }

    double seek_start = std::max(0.0, win_start - 5.0);
    av_seek_frame(sf.fmt, -1, static_cast<int64_t>(seek_start * AV_TIME_BASE), AVSEEK_FLAG_BACKWARD);
    avcodec_flush_buffers(dec);

    AVPacket *pkt = av_packet_alloc();
    const double tb = av_q2d(st->time_base);
    std::vector<double> pairs;

    while (!is_cancelled(jid) && av_read_frame(sf.fmt, pkt) >= 0) {
        if (pkt->stream_index == stream_index && pkt->pts != AV_NOPTS_VALUE) {
            double start = static_cast<double>(pkt->pts) * tb;
            if (start > win_end + 1.0) {
                av_packet_unref(pkt);
                break;
            }
            double dur = (pkt->duration > 0) ? static_cast<double>(pkt->duration) * tb : 0.0;
            double end = start + dur;

            AVSubtitle sub{};
            int got_sub = 0;
            if (avcodec_decode_subtitle2(dec, &sub, &got_sub, pkt) >= 0 && got_sub) {
                if (dur <= 0.0 && sub.end_display_time > sub.start_display_time)
                    end = start + (sub.end_display_time - sub.start_display_time) / 1000.0;
                bool dialogue = false;
                for (unsigned int r = 0; r < sub.num_rects; r++) {
                    AVSubtitleRect *rect = sub.rects[r];
                    if (!rect)
                        continue;
                    if (rect->type == SUBTITLE_ASS && rect->ass &&
                        is_dialogue_text(extract_ass_rect_text(rect->ass))) {
                        dialogue = true;
                        break;
                    }
                    if (rect->type == SUBTITLE_TEXT && rect->text &&
                        is_dialogue_text(rect->text)) {
                        dialogue = true;
                        break;
                    }
                }
                avsubtitle_free(&sub);
                if (dialogue && end > start && end >= win_start && start <= win_end) {
                    pairs.push_back(start);
                    pairs.push_back(end);
                }
            }
        }
        av_packet_unref(pkt);
    }

    av_packet_free(&pkt);
    avcodec_free_context(&dec);

    if (is_cancelled(jid) || pairs.empty())
        return nullptr;

    jdoubleArray out = env->NewDoubleArray(static_cast<jsize>(pairs.size()));
    if (out)
        env->SetDoubleArrayRegion(out, 0, static_cast<jsize>(pairs.size()), pairs.data());
    return out;
}

} // extern "C"
