#define _CRT_SECURE_NO_WARNINGS
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <objidlbase.h>
#if defined(__has_include) && __has_include(<audioclientactivationparams.h>)
#include <audioclientactivationparams.h>
#else
#ifndef VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK
#define VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK L"VAD\\Process_Loopback"
#endif
typedef enum PROCESS_LOOPBACK_MODE {
    PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE = 0,
    PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE = 1
} PROCESS_LOOPBACK_MODE;
typedef struct AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS {
    DWORD TargetProcessId;
    PROCESS_LOOPBACK_MODE ProcessLoopbackMode;
} AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS;
typedef enum AUDIOCLIENT_ACTIVATION_TYPE {
    AUDIOCLIENT_ACTIVATION_TYPE_DEFAULT = 0,
    AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK = 1
} AUDIOCLIENT_ACTIVATION_TYPE;
typedef struct AUDIOCLIENT_ACTIVATION_PARAMS {
    AUDIOCLIENT_ACTIVATION_TYPE ActivationType;
    union {
        AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS ProcessLoopbackParams;
    };
} AUDIOCLIENT_ACTIVATION_PARAMS;
#endif
static_assert(sizeof(AUDIOCLIENT_ACTIVATION_PARAMS) == 12, "AUDIOCLIENT_ACTIVATION_PARAMS ABI mismatch");

#include <bcrypt.h>
#include <opus.h>
#include "../protocol.h"
#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <thread>
#include <vector>
#include <cstdlib>

using Clock = std::chrono::steady_clock;
static std::atomic<bool> stopping{false};
static BOOL WINAPI control(DWORD type) { if (type == CTRL_C_EVENT || type == CTRL_BREAK_EVENT || type == CTRL_CLOSE_EVENT) { stopping = true; return TRUE; } return FALSE; }
template<class T> static void release(T *&p) { if (p) { p->Release(); p = nullptr; } }
#include "audio.hpp"
#include "mute.hpp"
struct Format { unsigned rate, channels, bytes; bool floating; };
static bool parse_format(const WAVEFORMATEX *w, Format &f) {
    static const GUID pcm = {1, 0, 0x10, {0x80,0,0,0xaa,0,0x38,0x9b,0x71}};
    static const GUID ieee_float = {3, 0, 0x10, {0x80,0,0,0xaa,0,0x38,0x9b,0x71}};
    WORD tag = w->wFormatTag;
    if (tag == WAVE_FORMAT_EXTENSIBLE && w->cbSize >= 22) {
        auto ext = reinterpret_cast<const WAVEFORMATEXTENSIBLE*>(w);
        if (IsEqualGUID(ext->SubFormat, ieee_float)) tag = WAVE_FORMAT_IEEE_FLOAT;
        else if (IsEqualGUID(ext->SubFormat, pcm)) tag = WAVE_FORMAT_PCM;
        else return false;
        if (ext->Samples.wValidBitsPerSample != w->wBitsPerSample) return false;
    }
    f = {w->nSamplesPerSec, w->nChannels, static_cast<unsigned>(w->wBitsPerSample / 8), tag == WAVE_FORMAT_IEEE_FLOAT};
    return (f.rate == 44100 || f.rate == 48000) && (f.channels == 1 || f.channels == 2) && w->nBlockAlign == f.channels * f.bytes && ((f.floating && f.bytes == 4) || (tag == WAVE_FORMAT_PCM && (f.bytes == 2 || f.bytes == 3 || f.bytes == 4)));
}
static float read_sample(const BYTE *p, const Format &f) {
    if (f.floating) { float v; memcpy(&v, p, 4); return v; }
    if (f.bytes == 2) { int16_t v; memcpy(&v,p,2); return v / 32768.0f; }
    if (f.bytes == 3) { int32_t v = p[0] | (p[1] << 8) | (p[2] << 16); if (v & 0x800000) v |= ~0xffffff; return v / 8388608.0f; }
    int32_t v; memcpy(&v,p,4); return static_cast<float>(v / 2147483648.0);
}
static HRESULT default_device(IMMDeviceEnumerator *enumerator, IMMDevice **device) { return enumerator->GetDefaultAudioEndpoint(eRender, eConsole, device); }

using ActivateAudioInterfaceAsyncFn = HRESULT (WINAPI *)(
    LPCWSTR deviceInterfacePath,
    REFIID riid,
    PROPVARIANT *activationParams,
    IActivateAudioInterfaceCompletionHandler *completionHandler,
    IActivateAudioInterfaceAsyncOperation **activationOperation);

static ActivateAudioInterfaceAsyncFn load_activate_audio_interface_async() {
    static std::atomic<int> state{0}; // 0=unloaded, 1=loaded
    static ActivateAudioInterfaceAsyncFn fn = nullptr;
    static std::mutex load_mutex;
    if (state.load(std::memory_order_acquire) == 0) {
        std::lock_guard<std::mutex> lock(load_mutex);
        if (state.load(std::memory_order_relaxed) == 0) {
            HMODULE mod = LoadLibraryW(L"mmdevapi.dll");
            if (mod) {
                fn = reinterpret_cast<ActivateAudioInterfaceAsyncFn>(
                    reinterpret_cast<void*>(GetProcAddress(mod, "ActivateAudioInterfaceAsync")));
            }
            state.store(1, std::memory_order_release);
        }
    }
    return fn;
}

class ProcessLoopbackHandler final
    : public IActivateAudioInterfaceCompletionHandler, public IAgileObject {
    std::atomic<ULONG> refs_{1};
    std::mutex mutex_;
    HANDLE done_{nullptr};
    HRESULT hr_{E_FAIL};
    IAudioClient *client_{nullptr};

public:
    explicit ProcessLoopbackHandler(HANDLE done) : done_(done) {}
    ~ProcessLoopbackHandler() {
        std::lock_guard<std::mutex> lock(mutex_);
        release(client_);
    }

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void **ppv) override {
        if (!ppv) return E_POINTER;
        if (IsEqualIID(riid, __uuidof(IUnknown)) ||
            IsEqualIID(riid, __uuidof(IActivateAudioInterfaceCompletionHandler))) {
            *ppv = static_cast<IActivateAudioInterfaceCompletionHandler*>(this);
            AddRef();
            return S_OK;
        }
        if (IsEqualIID(riid, __uuidof(IAgileObject))) {
            *ppv = static_cast<IAgileObject*>(this);
            AddRef();
            return S_OK;
        }
        *ppv = nullptr;
        return E_NOINTERFACE;
    }

    ULONG STDMETHODCALLTYPE AddRef() override { return ++refs_; }
    ULONG STDMETHODCALLTYPE Release() override {
        ULONG n = --refs_;
        if (n == 0) delete this;
        return n;
    }

    HRESULT STDMETHODCALLTYPE ActivateCompleted(IActivateAudioInterfaceAsyncOperation *op) override {
        HRESULT activate_hr = E_FAIL;
        IUnknown *unk = nullptr;
        HRESULT get_hr = op ? op->GetActivateResult(&activate_hr, &unk) : E_POINTER;
        HRESULT final_hr = FAILED(get_hr) ? get_hr : activate_hr;
        IAudioClient *client = nullptr;
        if (SUCCEEDED(final_hr) && unk) {
            final_hr = unk->QueryInterface(__uuidof(IAudioClient), reinterpret_cast<void**>(&client));
        }
        release(unk);
        {
            std::lock_guard<std::mutex> lock(mutex_);
            if (done_) {
                release(client_);
                hr_ = final_hr;
                client_ = client;
                client = nullptr;
                SetEvent(done_);
            }
        }
        release(client);
        return S_OK;
    }

    void detach_event() {
        std::lock_guard<std::mutex> lock(mutex_);
        done_ = nullptr;
    }

    HRESULT take_result(IAudioClient **out) {
        std::lock_guard<std::mutex> lock(mutex_);
        *out = client_;
        client_ = nullptr;
        return hr_;
    }
};

static bool is_unsupported_hr(HRESULT hr) {
    return hr == E_NOTIMPL ||
           hr == E_INVALIDARG ||
           hr == E_NOINTERFACE ||
           hr == HRESULT_FROM_WIN32(ERROR_NOT_SUPPORTED) ||
           hr == HRESULT_FROM_WIN32(ERROR_FILE_NOT_FOUND) ||
           hr == HRESULT_FROM_WIN32(ERROR_PROC_NOT_FOUND);
}

static HRESULT activate_process_loopback(IAudioClient **out_client) {
    *out_client = nullptr;
    auto activate_async = load_activate_audio_interface_async();
    if (!activate_async) return HRESULT_FROM_WIN32(ERROR_PROC_NOT_FOUND);

    HANDLE done = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    if (!done) return HRESULT_FROM_WIN32(GetLastError());

    auto *handler = new ProcessLoopbackHandler(done);
    AUDIOCLIENT_ACTIVATION_PARAMS params{};
    params.ActivationType = AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK;
    params.ProcessLoopbackParams.TargetProcessId = GetCurrentProcessId();
    params.ProcessLoopbackParams.ProcessLoopbackMode = PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE;

    PROPVARIANT activate_params{};
    activate_params.vt = VT_BLOB;
    activate_params.blob.cbSize = sizeof(params);
    activate_params.blob.pBlobData = reinterpret_cast<BYTE*>(&params);

    IActivateAudioInterfaceAsyncOperation *op = nullptr;
    HRESULT hr = activate_async(VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK,
                                __uuidof(IAudioClient),
                                &activate_params,
                                handler,
                                &op);
    if (SUCCEEDED(hr)) {
        DWORD wait = WAIT_TIMEOUT;
        for (int i = 0; i < 50 && !stopping; ++i) {
            wait = WaitForSingleObject(done, 100);
            if (wait != WAIT_TIMEOUT) break;
        }
        handler->detach_event();
        if (wait == WAIT_OBJECT_0) {
            hr = handler->take_result(out_client);
        } else {
            hr = stopping ? E_ABORT : HRESULT_FROM_WIN32(ERROR_TIMEOUT);
        }
    } else {
        handler->detach_event();
    }
    release(op);
    handler->Release();
    CloseHandle(done);
    return hr;
}

static WAVEFORMATEX make_wave_format(WORD tag, WORD bits) {
    WAVEFORMATEX wfx{};
    wfx.wFormatTag = tag;
    wfx.nChannels = 2;
    wfx.nSamplesPerSec = 48000;
    wfx.wBitsPerSample = bits;
    wfx.nBlockAlign = static_cast<WORD>(wfx.nChannels * (wfx.wBitsPerSample / 8));
    wfx.nAvgBytesPerSec = wfx.nSamplesPerSec * wfx.nBlockAlign;
    wfx.cbSize = 0;
    return wfx;
}

static HRESULT init_process_loopback_client(IAudioClient *client, Format &format) {
    // Process Loopback does not support GetMixFormat(); initialize directly.
    const DWORD base_flags = AUDCLNT_STREAMFLAGS_LOOPBACK |
                             AUDCLNT_STREAMFLAGS_EVENTCALLBACK |
                             AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM;
    const DWORD flag_candidates[] = {
        base_flags | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY,
        base_flags
    };
    const WAVEFORMATEX format_candidates[] = {
        make_wave_format(WAVE_FORMAT_IEEE_FLOAT, 32),
        make_wave_format(WAVE_FORMAT_PCM, 16)
    };
    HRESULT hr = E_FAIL;
    for (const auto &wfx : format_candidates) {
        for (DWORD flags : flag_candidates) {
            hr = client->Initialize(AUDCLNT_SHAREMODE_SHARED, flags, 0, 0, &wfx, nullptr);
            if (SUCCEEDED(hr)) {
                parse_format(&wfx, format);
                return hr;
            }
        }
    }
    return hr;
}

static void pump_capture(IAudioCaptureClient *capture_client, HANDLE event, const Format &format,
                         AudioQueue &q, bool is_process_loopback, IMMDeviceEnumerator *enumerator,
                         LPCWSTR endpoint_id, SpeakerMuteGuard &mute, HRESULT &out_hr) {
    Resampler resampler;
    auto check = Clock::now();
    out_hr = S_OK;
    while (!stopping) {
        WaitForSingleObject(event, 100);
        UINT32 count = 0;
        out_hr = capture_client->GetNextPacketSize(&count);
        if (FAILED(out_hr)) break;
        while (count && !stopping) {
            BYTE *data = nullptr; UINT32 frames = 0; DWORD flags = 0;
            out_hr = capture_client->GetBuffer(&data, &frames, &flags, nullptr, nullptr);
            if (FAILED(out_hr)) break;
            if (flags & AUDCLNT_BUFFERFLAGS_DATA_DISCONTINUITY) {
                q.clear();
                resampler = Resampler{};
                fprintf(stderr, "capture: discontinuity\n");
            }
            std::vector<BYTE> copy;
            if (!(flags & AUDCLNT_BUFFERFLAGS_SILENT)) {
                copy.assign(data, data + frames * format.channels * format.bytes);
            }
            out_hr = capture_client->ReleaseBuffer(frames);
            if (FAILED(out_hr)) break;
            for (UINT32 i = 0; i < frames; ++i) {
                float l = 0, r = 0;
                if (!(flags & AUDCLNT_BUFFERFLAGS_SILENT)) {
                    const BYTE *p = copy.data() + i * format.channels * format.bytes;
                    l = read_sample(p, format);
                    r = format.channels == 2 ? read_sample(p + format.bytes, format) : l;
                }
                resampler.add(l, r, format.rate, q);
            }
            out_hr = capture_client->GetNextPacketSize(&count);
            if (FAILED(out_hr)) break;
        }
        if (FAILED(out_hr)) break;
        if (Clock::now() - check >= std::chrono::seconds(2)) {
            check = Clock::now();
            if (is_process_loopback) {
                mute.sync_endpoint();
            } else {
                IMMDevice *current = nullptr; LPWSTR current_id = nullptr;
                HRESULT current_hr = default_device(enumerator, &current);
                if (SUCCEEDED(current_hr)) current_hr = current->GetId(&current_id);
                bool changed = FAILED(current_hr) || !current_id || wcscmp(endpoint_id, current_id) != 0;
                CoTaskMemFree(current_id); release(current);
                if (changed) { out_hr = AUDCLNT_E_DEVICE_INVALIDATED; break; }
            }
        }
    }
}

static void capture(AudioQueue &q, SpeakerMuteGuard &mute) {
#ifdef PAB_TESTING
    if (const char *source=std::getenv("PAB_TEST_SOURCE")) {
        if (!strcmp(source,"none")) { while (!stopping) Sleep(10); return; }
        if (!strcmp(source,"tone")) { unsigned phase=0; while (!stopping) { for (int i=0;i<480;++i) { int16_t v=(phase++ % 48 < 24) ? 12000 : -12000; q.push(v,v); } Sleep(10); } return; }
    }
#endif
    HRESULT init = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (FAILED(init)) { fprintf(stderr,"capture: COM initialization failed 0x%08lx\n", static_cast<unsigned long>(init)); return; }
    IMMDeviceEnumerator *enumerator = nullptr;
    HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator), reinterpret_cast<void**>(&enumerator));
    if (FAILED(hr)) { fprintf(stderr,"capture: device enumerator failed 0x%08lx\n",static_cast<unsigned long>(hr)); CoUninitialize(); return; }
    bool try_process_loopback = true;
    bool logged_fallback = false;
    while (!stopping) {
        if (try_process_loopback) {
            IAudioClient *client = nullptr;
            IAudioCaptureClient *capture_client = nullptr;
            HANDLE event = nullptr;
            Format format{};
            hr = activate_process_loopback(&client);
            if (SUCCEEDED(hr)) hr = init_process_loopback_client(client, format);
            if (SUCCEEDED(hr)) {
                event = CreateEventW(nullptr, FALSE, FALSE, nullptr);
                if (!event) hr = HRESULT_FROM_WIN32(GetLastError());
            }
            if (SUCCEEDED(hr)) hr = client->SetEventHandle(event);
            if (SUCCEEDED(hr)) hr = client->GetService(__uuidof(IAudioCaptureClient), reinterpret_cast<void**>(&capture_client));
            if (SUCCEEDED(hr)) hr = client->Start();
            if (SUCCEEDED(hr)) {
                fprintf(stderr, "capture: process loopback active (%u Hz, %u channels, %u-bit %s, unity gain)\n",
                        format.rate, format.channels, format.bytes * 8, format.floating ? "float" : "PCM");
                mute.set_loopback_active(true);
                pump_capture(capture_client, event, format, q, true, enumerator, nullptr, mute, hr);
                client->Stop();
                mute.set_loopback_active(false);
                q.clear();
                if (event) CloseHandle(event);
                release(capture_client);
                release(client);
                if (!stopping) {
                    fprintf(stderr, "capture: process loopback interrupted (0x%08lx), retrying\n",
                            static_cast<unsigned long>(hr));
                    for (int i = 0; i < 20 && !stopping; ++i) Sleep(100);
                }
                continue;
            }
            mute.set_loopback_active(false);
            if (event) CloseHandle(event);
            release(capture_client);
            release(client);
            if (is_unsupported_hr(hr)) try_process_loopback = false;
            if (!stopping && !logged_fallback) {
                fprintf(stderr,
                        "capture: process loopback unavailable (0x%08lx); falling back to default endpoint loopback "
                        "(laptop speakers will remain audible and master volume affects loudness)\n",
                        static_cast<unsigned long>(hr));
                logged_fallback = true;
            }
        }

        IMMDevice *device = nullptr; IAudioClient *client = nullptr; IAudioCaptureClient *capture_client = nullptr;
        WAVEFORMATEX *wave = nullptr; HANDLE event = nullptr; LPWSTR id = nullptr;
        Format format{};
        mute.set_loopback_active(false);
        hr = default_device(enumerator, &device);
        if (SUCCEEDED(hr)) hr = device->GetId(&id);
        if (SUCCEEDED(hr)) hr = device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, reinterpret_cast<void**>(&client));
        if (SUCCEEDED(hr)) hr = client->GetMixFormat(&wave);
        if (SUCCEEDED(hr) && !parse_format(wave,format)) { fprintf(stderr,"capture: unsupported endpoint format: %u Hz, %u channels, %u bits, tag 0x%x\n",static_cast<unsigned>(wave->nSamplesPerSec),wave->nChannels,wave->wBitsPerSample,wave->wFormatTag); hr = AUDCLNT_E_UNSUPPORTED_FORMAT; }
        if (SUCCEEDED(hr)) hr = client->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK, 0, 0, wave, nullptr);
        if (SUCCEEDED(hr)) { event = CreateEventW(nullptr, FALSE, FALSE, nullptr); if (!event) hr = HRESULT_FROM_WIN32(GetLastError()); }
        if (SUCCEEDED(hr)) hr = client->SetEventHandle(event);
        if (SUCCEEDED(hr)) hr = client->GetService(__uuidof(IAudioCaptureClient), reinterpret_cast<void**>(&capture_client));
        if (SUCCEEDED(hr)) hr = client->Start();
        if (SUCCEEDED(hr)) {
            fprintf(stderr,"capture: default endpoint active (%u Hz, %u channels)\n",format.rate,format.channels);
            pump_capture(capture_client, event, format, q, false, enumerator, id, mute, hr);
            client->Stop();
        }
        if (!stopping) fprintf(stderr,"capture: endpoint unavailable (0x%08lx), retrying\n", static_cast<unsigned long>(hr));
        q.clear(); if (event) CloseHandle(event); CoTaskMemFree(id); CoTaskMemFree(wave); release(capture_client); release(client); release(device);
        for (int i=0;i<20 && !stopping;++i) Sleep(100);
    }
    mute.set_loopback_active(false);
    release(enumerator); CoUninitialize();
}
static uint64_t micros(Clock::time_point start) { return static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::microseconds>(Clock::now()-start).count()); }
static bool same(const sockaddr_in &a,const sockaddr_in &b) { return a.sin_addr.s_addr==b.sin_addr.s_addr && a.sin_port==b.sin_port; }
static void send_text(SOCKET s,const sockaddr_in &addr,const char *text) { sendto(s,text,static_cast<int>(strlen(text)),0,reinterpret_cast<const sockaddr*>(&addr),sizeof(addr)); }
static SOCKET bind_udp() {
    SOCKET s=socket(AF_INET,SOCK_DGRAM,IPPROTO_UDP); if (s==INVALID_SOCKET) return s;
    sockaddr_in addr{}; addr.sin_family=AF_INET; addr.sin_addr.s_addr=htonl(INADDR_ANY); addr.sin_port=htons(PA_DEFAULT_PORT);
    if (bind(s,reinterpret_cast<sockaddr*>(&addr),sizeof(addr))==SOCKET_ERROR) { closesocket(s); return INVALID_SOCKET; }
    u_long nonblocking=1; if (ioctlsocket(s,FIONBIO,&nonblocking)) { closesocket(s); return INVALID_SOCKET; }
    BOOL yes=TRUE; setsockopt(s,SOL_SOCKET,SO_BROADCAST,reinterpret_cast<const char*>(&yes),sizeof(yes));
    return s;
}
static void addresses() {
    char host[256]{}; if (gethostname(host,sizeof(host))) return;
    addrinfo hints{}; hints.ai_family=AF_INET; addrinfo *list=nullptr;
    if (getaddrinfo(host,nullptr,&hints,&list)) return;
    for (auto p=list;p;p=p->ai_next) { char ip[INET_ADDRSTRLEN]{}; auto a=reinterpret_cast<sockaddr_in*>(p->ai_addr); if (inet_ntop(AF_INET,&a->sin_addr,ip,sizeof(ip))) printf("IPv4: %s\n",ip); }
    freeaddrinfo(list);
}
static int wifi(bool keep_speakers) {
    SOCKET sock=bind_udp(); if (sock==INVALID_SOCKET) { fprintf(stderr,"wifi: UDP bind failed: %d\n",WSAGetLastError()); return 1; }
    uint32_t random=0;
    do { if (BCryptGenRandom(nullptr,reinterpret_cast<PUCHAR>(&random),sizeof(random),BCRYPT_USE_SYSTEM_PREFERRED_RNG)<0) { fprintf(stderr,"wifi: secure random generator failed\n"); closesocket(sock); return 1; } } while (random>=4294000000U);
    char pin[7]; snprintf(pin,sizeof(pin),"%06u",static_cast<unsigned>(random % 1000000U));
    int error=0; OpusEncoder *encoder=opus_encoder_create(48000,2,OPUS_APPLICATION_AUDIO,&error);
    if (!encoder || error!=OPUS_OK) { fprintf(stderr,"wifi: Opus initialization failed\n"); closesocket(sock); return 1; }
    opus_encoder_ctl(encoder,OPUS_SET_BITRATE(PA_DEFAULT_BITRATE));
    opus_encoder_ctl(encoder,OPUS_SET_SIGNAL(OPUS_SIGNAL_MUSIC));
    opus_encoder_ctl(encoder,OPUS_SET_INBAND_FEC(0));
    opus_encoder_ctl(encoder,OPUS_SET_COMPLEXITY(5));
    printf("PIN: %s\n",pin); addresses();
    if (keep_speakers) puts("Speakers: kept unmuted (--keep-speakers)");
    puts("Listening on UDP 19850. Ctrl+C to stop."); fflush(stdout);
    SpeakerMuteGuard mute(keep_speakers);
    AudioQueue queue; std::thread audio(capture,std::ref(queue),std::ref(mute));
    auto start=Clock::now(); uint64_t last_beacon=0,last_seen=0,last_audio=0,last_keepalive=0; uint32_t seq=0; bool connected=false,idle=false; sockaddr_in peer{};
    char hostname[64]="Windows"; gethostname(hostname,sizeof(hostname)-1);
    sockaddr_in broadcast{}; broadcast.sin_family=AF_INET; broadcast.sin_port=htons(PA_DISCOVERY_PORT); broadcast.sin_addr.s_addr=htonl(INADDR_BROADCAST);
    auto packet = [&](uint8_t flags,const unsigned char *payload,int length,unsigned frames) {
        unsigned char bytes[PA_HEADER_BYTES+PA_MAX_PAYLOAD]; pa_header_t h{PA_MAGIC,PA_VERSION,flags,seq++,static_cast<uint32_t>(micros(start)),static_cast<uint16_t>(length),static_cast<uint16_t>(frames)};
        pa_pack_header(bytes,&h); if (length) memcpy(bytes+PA_HEADER_BYTES,payload,length);
        sendto(sock,reinterpret_cast<const char*>(bytes),PA_HEADER_BYTES+length,0,reinterpret_cast<sockaddr*>(&peer),sizeof(peer));
    };
    while (!stopping) {
        uint64_t now=micros(start); char msg[128]; sockaddr_in src{}; int src_len=sizeof(src); int n;
        while ((n=recvfrom(sock,msg,sizeof(msg)-1,0,reinterpret_cast<sockaddr*>(&src),&src_len))>0) {
            msg[n]=0; while (n && (msg[n-1]=='\r'||msg[n-1]=='\n'||msg[n-1]==' ')) msg[--n]=0;
            if (!strncmp(msg,"PAB_SUB",7) && (n==7 || msg[7]==' ')) {
                unsigned diff=static_cast<unsigned>(n!=14); for (int i=0;i<6;++i) diff |= static_cast<unsigned>((n>8+i ? msg[8+i] : 0)^pin[i]);
                if (n<8 || msg[7]!=' ' || diff) send_text(sock,src,"PAB_DENY\n");
                else { bool new_peer=!connected || !same(peer,src); peer=src; connected=true; last_seen=now; send_text(sock,peer,"PAB_ACK\n"); mute.set_client_connected(true); if (new_peer && idle) packet(PA_FLAG_SILENCE_START,nullptr,0,0); }
            } else if (connected && same(peer,src) && !strcmp(msg,"PAB_PING")) last_seen=now;
            else if (connected && same(peer,src) && !strcmp(msg,"PAB_BYE")) { connected=false; last_beacon=0; mute.set_client_connected(false); }
            src_len=sizeof(src);
        }
        if (connected && now-last_seen>6000000) { connected=false; last_beacon=0; mute.set_client_connected(false); }
        if (!connected && (!last_beacon || now-last_beacon>=2000000)) { char beacon[128]; snprintf(beacon,sizeof(beacon),"PAB2|%s|%u|opus\n",hostname,PA_DEFAULT_PORT); send_text(sock,broadcast,beacon); last_beacon=now; }
        std::array<int16_t,PA_WIFI_SAMPLE_FRAMES*2> frame{}; int processed=0;
        while (processed++ < 10 && queue.pop(frame)) {
            bool sound=std::any_of(frame.begin(),frame.end(),[](int16_t s){ return s<=-16 || s>=16; });
            if (sound) { last_audio=now; if (idle) opus_encoder_ctl(encoder,OPUS_RESET_STATE); idle=false; }
            if (connected && !idle && (sound || now-last_audio<1500000)) { unsigned char encoded[PA_MAX_PAYLOAD]; int len=opus_encode(encoder,frame.data(),PA_WIFI_SAMPLE_FRAMES,encoded,sizeof(encoded)); if (len>0) packet(PA_FLAG_OPUS,encoded,len,PA_WIFI_SAMPLE_FRAMES); }
        }
        if (!idle && now-last_audio>=1500000) { idle=true; last_keepalive=now; if (connected) packet(PA_FLAG_SILENCE_START,nullptr,0,0); }
        else if (idle && connected && now-last_keepalive>=1000000) { packet(PA_FLAG_KEEPALIVE,nullptr,0,0); last_keepalive=now; }
        Sleep(5);
    }
    mute.set_client_connected(false);
    if (connected) for (int i=0;i<3;++i) { send_text(sock,peer,"PAB_HOST_BYE\n"); Sleep(10); }
    audio.join(); fprintf(stderr,"capture: dropped %llu sample frames due to queue overflow\n",static_cast<unsigned long long>(queue.overflow)); opus_encoder_destroy(encoder); closesocket(sock); return 0;
}
#include "usb.hpp"

static int doctor() {
    int result=0; HRESULT init_hr=CoInitializeEx(nullptr,COINIT_MULTITHREADED); HRESULT hr=init_hr; IMMDeviceEnumerator *e=nullptr; IMMDevice *d=nullptr; IAudioClient *c=nullptr; WAVEFORMATEX *w=nullptr;
    if (SUCCEEDED(hr)) hr=CoCreateInstance(__uuidof(MMDeviceEnumerator),nullptr,CLSCTX_ALL,__uuidof(IMMDeviceEnumerator),reinterpret_cast<void**>(&e));
    if (SUCCEEDED(hr)) hr=default_device(e,&d);
    if (SUCCEEDED(hr)) hr=d->Activate(__uuidof(IAudioClient),CLSCTX_ALL,nullptr,reinterpret_cast<void**>(&c));
    if (SUCCEEDED(hr)) hr=c->GetMixFormat(&w);
    Format f{}; if (SUCCEEDED(hr) && parse_format(w,f)) printf("Endpoint: %u Hz, %u channels, %u-bit %s\n",f.rate,f.channels,f.bytes*8,f.floating?"float":"PCM");
    else { fprintf(stderr,"Endpoint: unavailable or unsupported (0x%08lx)\n",static_cast<unsigned long>(hr)); result=1; }
    CoTaskMemFree(w); release(c); release(d); release(e);
    if (SUCCEEDED(init_hr)) {
        IAudioClient *pl = nullptr;
        HRESULT pl_hr = activate_process_loopback(&pl);
        Format pl_fmt{};
        if (SUCCEEDED(pl_hr)) pl_hr = init_process_loopback_client(pl, pl_fmt);
        if (SUCCEEDED(pl_hr)) puts("Process loopback: available (unity gain + speaker auto-mute)");
        else printf("Process loopback: unavailable (0x%08lx; fallback to device loopback)\n", static_cast<unsigned long>(pl_hr));
        release(pl);
        CoUninitialize();
    } else {
        printf("Process loopback: unavailable (COM init failed: 0x%08lx)\n", static_cast<unsigned long>(init_hr));
    }
    SOCKET s=bind_udp(); if (s==INVALID_SOCKET) { fprintf(stderr,"UDP 19850: bind failed (%d)\n",WSAGetLastError()); result=1; } else { puts("UDP 19850: bind available (firewall not checked)"); closesocket(s); }
    char adb[MAX_PATH]; if (SearchPathA(nullptr,"adb.exe",nullptr,MAX_PATH,adb,nullptr)) puts("ADB: found"); else puts("ADB: not found (optional for Wi-Fi)");
    addresses(); return result;
}
int main(int argc,char **argv) {
    auto usage = []() {
        fprintf(stderr,"Usage: phone-audio.exe doctor | wifi [--keep-speakers] | usb [--serial SERIAL] [--keep-speakers]\n");
        return 2;
    };
    if (argc < 2) return usage();
    const char *mode = argv[1];
    bool keep_speakers = false;
    const char *serial = nullptr;
    if (!strcmp(mode, "doctor")) {
        if (argc != 2) return usage();
    } else if (!strcmp(mode, "wifi")) {
        for (int i = 2; i < argc; ++i) {
            if (!strcmp(argv[i], "--keep-speakers") && !keep_speakers) keep_speakers = true;
            else return usage();
        }
    } else if (!strcmp(mode, "usb")) {
        for (int i = 2; i < argc; ++i) {
            if (!strcmp(argv[i], "--keep-speakers") && !keep_speakers) keep_speakers = true;
            else if (!strcmp(argv[i], "--serial") && !serial && i + 1 < argc) serial = argv[++i];
            else return usage();
        }
    } else {
        return usage();
    }
    WSADATA wsa{}; int rc=WSAStartup(MAKEWORD(2,2),&wsa); if (rc) { fprintf(stderr,"Winsock: %d\n",rc); return 1; }
    SetConsoleCtrlHandler(control,TRUE);
    int result = !strcmp(mode,"doctor") ? doctor() : (!strcmp(mode,"wifi") ? wifi(keep_speakers) : usb(serial, keep_speakers));
    WSACleanup(); return result;
}
