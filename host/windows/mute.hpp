#pragma once
#include <endpointvolume.h>
#include <mmdeviceapi.h>
#include <cstdio>
#include <mutex>
#include <string>

// {8E4A3A6D-7F3E-4C4B-9C4E-3A1B8E0D5F12}
static const GUID kMuteEventContext = {
    0x8e4a3a6d, 0x7f3e, 0x4c4b, {0x9c, 0x4e, 0x3a, 0x1b, 0x8e, 0x0d, 0x5f, 0x12}
};

// RAII guard that mutes the default render endpoint while Process Loopback is
// actively capturing and a client is connected, unless --keep-speakers is set.
// Always restores the previous mute state only if this guard applied the mute.
class SpeakerMuteGuard {
    const bool keep_speakers_;
    std::mutex mutex_;
    bool client_connected_ = false;
    bool loopback_active_ = false;
    bool we_muted_ = false;
    BOOL prev_muted_ = FALSE;
    std::wstring muted_endpoint_id_;
    std::wstring checked_endpoint_id_;

    struct ComScope {
        bool uninit = false;
        ComScope() {
            HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
            uninit = SUCCEEDED(hr); // S_OK or S_FALSE; never uninit on RPC_E_CHANGED_MODE.
        }
        ~ComScope() {
            if (uninit) CoUninitialize();
        }
    };

    static IMMDeviceEnumerator *create_enumerator() {
        IMMDeviceEnumerator *enumerator = nullptr;
        HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                                      __uuidof(IMMDeviceEnumerator),
                                      reinterpret_cast<void**>(&enumerator));
        return SUCCEEDED(hr) ? enumerator : nullptr;
    }

    static HRESULT open_endpoint_volume(IMMDevice *device, IAudioEndpointVolume **vol) {
        return device->Activate(__uuidof(IAudioEndpointVolume), CLSCTX_ALL, nullptr,
                                reinterpret_cast<void**>(vol));
    }

    void restore_locked(IMMDeviceEnumerator *enumerator) {
        if (!we_muted_) return;
        std::wstring id = muted_endpoint_id_;
        BOOL prev = prev_muted_;
        we_muted_ = false;
        muted_endpoint_id_.clear();

        if (!enumerator || id.empty()) return;
        IMMDevice *device = nullptr;
        IAudioEndpointVolume *vol = nullptr;
        HRESULT hr = enumerator->GetDevice(id.c_str(), &device);
        if (SUCCEEDED(hr)) hr = open_endpoint_volume(device, &vol);
        if (SUCCEEDED(hr)) hr = vol->SetMute(prev, &kMuteEventContext);
        if (SUCCEEDED(hr)) {
            fprintf(stderr, "speakers: restored default output\n");
        } else {
            fprintf(stderr, "speakers: failed to restore default output (0x%08lx)\n",
                    static_cast<unsigned long>(hr));
        }
        release(vol);
        release(device);
    }

    void mute_default_locked(IMMDeviceEnumerator *enumerator) {
        if (!enumerator) return;
        IMMDevice *device = nullptr;
        LPWSTR raw_id = nullptr;
        IAudioEndpointVolume *vol = nullptr;
        HRESULT hr = enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device);
        if (SUCCEEDED(hr)) hr = device->GetId(&raw_id);
        if (SUCCEEDED(hr) && raw_id) {
            std::wstring current_id(raw_id);
            hr = open_endpoint_volume(device, &vol);
            BOOL currently_muted = FALSE;
            if (SUCCEEDED(hr)) hr = vol->GetMute(&currently_muted);
            if (SUCCEEDED(hr)) {
                checked_endpoint_id_ = current_id;
                if (!currently_muted) {
                    hr = vol->SetMute(TRUE, &kMuteEventContext);
                    if (SUCCEEDED(hr)) {
                        we_muted_ = true;
                        prev_muted_ = currently_muted;
                        muted_endpoint_id_ = current_id;
                        fprintf(stderr,
                                "speakers: muted default output while connected "
                                "(--keep-speakers to disable)\n");
                    } else {
                        fprintf(stderr, "speakers: failed to mute default output (0x%08lx)\n",
                                static_cast<unsigned long>(hr));
                    }
                }
            } else {
                fprintf(stderr, "speakers: failed to query mute state (0x%08lx)\n",
                        static_cast<unsigned long>(hr));
            }
        }
        CoTaskMemFree(raw_id);
        release(vol);
        release(device);
    }

    void reconcile_locked(bool check_endpoint_change) {
        const bool desired = !keep_speakers_ && client_connected_ && loopback_active_;
        if (!desired) {
            if (we_muted_) {
                ComScope com;
                IMMDeviceEnumerator *enumerator = create_enumerator();
                restore_locked(enumerator);
                release(enumerator);
            }
            checked_endpoint_id_.clear();
            return;
        }

        if (!we_muted_ && !checked_endpoint_id_.empty() && !check_endpoint_change) {
            return;
        }

        ComScope com;
        IMMDeviceEnumerator *enumerator = create_enumerator();
        if (!enumerator) return;

        if (we_muted_ && !check_endpoint_change) {
            release(enumerator);
            return;
        }

        if (!checked_endpoint_id_.empty()) {
            IMMDevice *current = nullptr;
            LPWSTR raw_id = nullptr;
            HRESULT hr = enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &current);
            if (SUCCEEDED(hr)) hr = current->GetId(&raw_id);
            std::wstring current_id = (SUCCEEDED(hr) && raw_id) ? std::wstring(raw_id) : std::wstring();
            CoTaskMemFree(raw_id);
            release(current);

            if (!current_id.empty() && current_id == checked_endpoint_id_) {
                release(enumerator);
                return;
            }
            // Default render endpoint changed (or disappeared): restore old endpoint first.
            restore_locked(enumerator);
            checked_endpoint_id_.clear();
            if (current_id.empty()) {
                release(enumerator);
                return;
            }
        }

        mute_default_locked(enumerator);
        release(enumerator);
    }

public:
    explicit SpeakerMuteGuard(bool keep_speakers) : keep_speakers_(keep_speakers) {}
    SpeakerMuteGuard(const SpeakerMuteGuard &) = delete;
    SpeakerMuteGuard &operator=(const SpeakerMuteGuard &) = delete;
    ~SpeakerMuteGuard() { restore(); }

    void set_client_connected(bool connected) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (client_connected_ == connected) return;
        client_connected_ = connected;
        reconcile_locked(false);
    }

    void set_loopback_active(bool active) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (loopback_active_ == active) return;
        loopback_active_ = active;
        reconcile_locked(false);
    }

    void sync_endpoint() {
        std::lock_guard<std::mutex> lock(mutex_);
        if (keep_speakers_ || !client_connected_ || !loopback_active_) return;
        reconcile_locked(true);
    }

    void restore() {
        std::lock_guard<std::mutex> lock(mutex_);
        client_connected_ = false;
        reconcile_locked(false);
    }
};
