// fufaudio: captures what this PC is playing and writes it to stdout as raw audio.
//
// Fufcord's Windows app runs this while you share your screen with sound. It talks
// to Windows' audio engine directly, so it doesn't care how the output device is
// set up (4-channel interfaces, surround headsets and so on).
//
// Mode 1 (Windows 10 2004 and later): "process loopback". Captures everything
//   EXCEPT Fufcord itself, so the people in the call don't hear their own voices back.
// Mode 2 (fallback): plain loopback of the default output device.
//
// Output: 12-byte header  "FUFA" <uint32 sample rate> <uint32 mode>
//         then interleaved 16-bit little-endian stereo samples, forever.
// Usage:  fufaudio.exe <pid of the Fufcord app>   [--device to force mode 2]

#include <windows.h>
#include <mmreg.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <audioclientactivationparams.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <io.h>
#include <fcntl.h>
#include <vector>

struct Fmt { int rate; int ch; int bits; bool isFloat; int block; };

static int fail(const char* what, HRESULT hr) {
    fprintf(stderr, "%s failed (0x%08lx)\n", what, (unsigned long)hr);
    fflush(stderr);
    return 1;
}

// ---- mode 1: everything except our own app -------------------------------------------------

struct Handler : public IActivateAudioInterfaceCompletionHandler, public IAgileObject {
    LONG ref;
    HANDLE done;
    HRESULT hr;
    IAudioClient* client;
    Handler() : ref(1), done(CreateEventW(NULL, FALSE, FALSE, NULL)), hr(E_FAIL), client(NULL) {}

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) {
        if (!ppv) return E_POINTER;
        if (riid == __uuidof(IUnknown) || riid == __uuidof(IActivateAudioInterfaceCompletionHandler)) {
            *ppv = static_cast<IActivateAudioInterfaceCompletionHandler*>(this);
        } else if (riid == __uuidof(IAgileObject)) {
            *ppv = static_cast<IAgileObject*>(this);
        } else { *ppv = NULL; return E_NOINTERFACE; }
        AddRef();
        return S_OK;
    }
    STDMETHODIMP_(ULONG) AddRef() { return (ULONG)InterlockedIncrement(&ref); }
    STDMETHODIMP_(ULONG) Release() { return (ULONG)InterlockedDecrement(&ref); }   // lives for the whole run

    STDMETHODIMP ActivateCompleted(IActivateAudioInterfaceAsyncOperation* op) {
        HRESULT activateHr = E_FAIL;
        IUnknown* unk = NULL;
        hr = op->GetActivateResult(&activateHr, &unk);
        if (SUCCEEDED(hr)) hr = activateHr;
        if (SUCCEEDED(hr) && unk) hr = unk->QueryInterface(__uuidof(IAudioClient), (void**)&client);
        if (unk) unk->Release();
        SetEvent(done);
        return S_OK;
    }
};
static Handler g_handler;

static HRESULT openProcessLoopback(DWORD pid, IAudioClient** out, HANDLE* ev, Fmt* fmt) {
    AUDIOCLIENT_ACTIVATION_PARAMS params;
    memset(&params, 0, sizeof(params));
    params.ActivationType = AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK;
    params.ProcessLoopbackParams.TargetProcessId = pid;
    params.ProcessLoopbackParams.ProcessLoopbackMode = PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE;

    PROPVARIANT pv;
    memset(&pv, 0, sizeof(pv));
    pv.vt = VT_BLOB;
    pv.blob.cbSize = sizeof(params);
    pv.blob.pBlobData = (BYTE*)&params;

    IActivateAudioInterfaceAsyncOperation* op = NULL;
    HRESULT hr = ActivateAudioInterfaceAsync(VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK, __uuidof(IAudioClient), &pv, &g_handler, &op);
    if (FAILED(hr)) return hr;
    DWORD w = WaitForSingleObject(g_handler.done, 5000);
    if (op) op->Release();
    if (w != WAIT_OBJECT_0) return HRESULT_FROM_WIN32(ERROR_TIMEOUT);
    if (FAILED(g_handler.hr) || !g_handler.client) return FAILED(g_handler.hr) ? g_handler.hr : E_FAIL;

    // This virtual device has no format of its own: we say what we want and Windows converts.
    WAVEFORMATEX wf;
    memset(&wf, 0, sizeof(wf));
    wf.wFormatTag = WAVE_FORMAT_PCM;
    wf.nChannels = 2;
    wf.nSamplesPerSec = 48000;
    wf.wBitsPerSample = 16;
    wf.nBlockAlign = 4;
    wf.nAvgBytesPerSec = 48000 * 4;

    IAudioClient* ac = g_handler.client;
    hr = ac->Initialize(AUDCLNT_SHAREMODE_SHARED,
                        AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM,
                        200000, 0, &wf, NULL);
    if (FAILED(hr)) { ac->Release(); return hr; }
    HANDLE e = CreateEventW(NULL, FALSE, FALSE, NULL);
    hr = ac->SetEventHandle(e);
    if (FAILED(hr)) { ac->Release(); CloseHandle(e); return hr; }

    fmt->rate = 48000; fmt->ch = 2; fmt->bits = 16; fmt->isFloat = false; fmt->block = 4;
    *out = ac; *ev = e;
    return S_OK;
}

// ---- mode 2: whatever the default output device is playing ------------------------------------

static HRESULT openDeviceLoopback(IAudioClient** out, Fmt* fmt) {
    IMMDeviceEnumerator* en = NULL;
    HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), NULL, CLSCTX_ALL, __uuidof(IMMDeviceEnumerator), (void**)&en);
    if (FAILED(hr)) return hr;
    IMMDevice* dev = NULL;
    hr = en->GetDefaultAudioEndpoint(eRender, eConsole, &dev);
    en->Release();
    if (FAILED(hr)) return hr;
    IAudioClient* ac = NULL;
    hr = dev->Activate(__uuidof(IAudioClient), CLSCTX_ALL, NULL, (void**)&ac);
    dev->Release();
    if (FAILED(hr)) return hr;

    WAVEFORMATEX* wf = NULL;
    hr = ac->GetMixFormat(&wf);          // use the device's own format, however many channels it has
    if (FAILED(hr)) { ac->Release(); return hr; }

    bool isFloat = false, known = false;
    if (wf->wFormatTag == WAVE_FORMAT_IEEE_FLOAT) { isFloat = true; known = true; }
    else if (wf->wFormatTag == WAVE_FORMAT_PCM) { known = true; }
    else if (wf->wFormatTag == WAVE_FORMAT_EXTENSIBLE && wf->cbSize >= 22) {
        WAVEFORMATEXTENSIBLE* x = (WAVEFORMATEXTENSIBLE*)wf;
        if (x->SubFormat.Data1 == 3) { isFloat = true; known = true; }      // IEEE float
        else if (x->SubFormat.Data1 == 1) { known = true; }                 // integer PCM
    }
    int bits = wf->wBitsPerSample;
    if (!known || wf->nChannels < 1 || (isFloat && bits != 32) || (!isFloat && bits != 16 && bits != 24 && bits != 32)) {
        CoTaskMemFree(wf); ac->Release();
        return AUDCLNT_E_UNSUPPORTED_FORMAT;
    }
    fmt->rate = (int)wf->nSamplesPerSec; fmt->ch = wf->nChannels; fmt->bits = bits; fmt->isFloat = isFloat; fmt->block = wf->nBlockAlign;

    hr = ac->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK, 2000000, 0, wf, NULL);
    CoTaskMemFree(wf);
    if (FAILED(hr)) { ac->Release(); return hr; }
    *out = ac;
    return S_OK;
}

// ---- sample conversion: anything in, 16-bit stereo out -------------------------------------------

static inline short clamp16(float v) {
    if (v > 1.0f) v = 1.0f; else if (v < -1.0f) v = -1.0f;
    return (short)(v * 32767.0f);
}
static inline short sampleAt(const BYTE* frame, int channel, const Fmt& f) {
    const BYTE* p = frame + channel * (f.bits / 8);
    if (f.isFloat) { float v; memcpy(&v, p, 4); return clamp16(v); }
    if (f.bits == 16) { short v; memcpy(&v, p, 2); return v; }
    if (f.bits == 24) { return (short)((p[2] << 8) | p[1]); }
    int v; memcpy(&v, p, 4); return (short)(v >> 16);
}

int wmain(int argc, wchar_t** argv) {
    DWORD pid = 0;
    bool forceDevice = false;
    for (int i = 1; i < argc; i++) {
        if (!wcscmp(argv[i], L"--device")) forceDevice = true;
        else if (!wcscmp(argv[i], L"--version")) { printf("fufaudio 1\n"); return 0; }
        else pid = (DWORD)_wtoi(argv[i]);
    }
    _setmode(_fileno(stdout), _O_BINARY);

    HRESULT hr = CoInitializeEx(NULL, COINIT_MULTITHREADED);
    if (FAILED(hr)) return fail("CoInitializeEx", hr);

    HANDLE parent = pid ? OpenProcess(SYNCHRONIZE, FALSE, pid) : NULL;
    IAudioClient* ac = NULL;
    HANDLE ev = NULL;
    Fmt fmt; memset(&fmt, 0, sizeof(fmt));
    unsigned int mode = 0;

    if (!forceDevice && pid) {
        hr = openProcessLoopback(pid, &ac, &ev, &fmt);
        if (SUCCEEDED(hr)) mode = 1;
        else { fprintf(stderr, "process loopback unavailable (0x%08lx), using device loopback\n", (unsigned long)hr); fflush(stderr); }
    }
    if (!mode) {
        hr = openDeviceLoopback(&ac, &fmt);
        if (FAILED(hr)) return fail("device loopback", hr);
        mode = 2;
    }

    IAudioCaptureClient* cc = NULL;
    hr = ac->GetService(__uuidof(IAudioCaptureClient), (void**)&cc);
    if (FAILED(hr)) return fail("GetService", hr);
    hr = ac->Start();
    if (FAILED(hr)) return fail("Start", hr);

    unsigned int rate = (unsigned int)fmt.rate;
    fwrite("FUFA", 1, 4, stdout);
    fwrite(&rate, 4, 1, stdout);
    fwrite(&mode, 4, 1, stdout);
    fflush(stdout);

    std::vector<short> outBuf;
    for (;;) {
        if (parent && WaitForSingleObject(parent, 0) == WAIT_OBJECT_0) break;      // Fufcord closed
        if (ev) WaitForSingleObject(ev, 100); else Sleep(10);

        UINT32 packet = 0;
        hr = cc->GetNextPacketSize(&packet);
        if (FAILED(hr)) return fail("GetNextPacketSize", hr);
        while (packet) {
            BYTE* data = NULL; UINT32 frames = 0; DWORD flags = 0;
            hr = cc->GetBuffer(&data, &frames, &flags, NULL, NULL);
            if (FAILED(hr)) return fail("GetBuffer", hr);
            outBuf.resize((size_t)frames * 2);
            if ((flags & AUDCLNT_BUFFERFLAGS_SILENT) || !data) {
                memset(outBuf.data(), 0, outBuf.size() * sizeof(short));
            } else {
                const int right = fmt.ch > 1 ? 1 : 0;
                for (UINT32 i = 0; i < frames; i++) {
                    const BYTE* frame = data + (size_t)i * fmt.block;
                    outBuf[(size_t)i * 2] = sampleAt(frame, 0, fmt);
                    outBuf[(size_t)i * 2 + 1] = sampleAt(frame, right, fmt);
                }
            }
            cc->ReleaseBuffer(frames);
            if (frames) {
                if (fwrite(outBuf.data(), sizeof(short), outBuf.size(), stdout) != outBuf.size()) return 0;   // nobody listening
                fflush(stdout);
            }
            hr = cc->GetNextPacketSize(&packet);
            if (FAILED(hr)) return fail("GetNextPacketSize", hr);
        }
    }
    ac->Stop();
    return 0;
}
