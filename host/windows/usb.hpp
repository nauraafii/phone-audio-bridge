// Windows ADB session. All subprocesses are started directly, never via cmd.exe.
#include <string>
#include <sstream>
#include <cctype>

static std::string quote_arg(const std::string &s) {
    std::string out="\""; size_t slashes=0;
    for (char c : s) {
        if (c=='\\') { ++slashes; continue; }
        if (c=='"') { out.append(slashes*2+1,'\\'); out+='"'; slashes=0; continue; }
        out.append(slashes,'\\'); slashes=0; out+=c;
    }
    out.append(slashes*2,'\\'); return out+'"';
}
struct Child {
    PROCESS_INFORMATION process{}; HANDLE reader=nullptr;
    bool start(const std::vector<std::string> &args) {
        SECURITY_ATTRIBUTES sa{sizeof(sa),nullptr,TRUE}; HANDLE writer=nullptr;
        if (!CreatePipe(&reader,&writer,&sa,0)) return false;
        SetHandleInformation(reader,HANDLE_FLAG_INHERIT,0);
        STARTUPINFOA si{}; si.cb=sizeof(si); si.dwFlags=STARTF_USESTDHANDLES; si.hStdOutput=writer; si.hStdError=writer; si.hStdInput=GetStdHandle(STD_INPUT_HANDLE);
        std::string line; for (auto &a:args) { if (!line.empty()) line+=' '; line+=quote_arg(a); }
        BOOL ok=CreateProcessA(args[0].c_str(),line.data(),nullptr,nullptr,TRUE,CREATE_NO_WINDOW,nullptr,nullptr,&si,&process);
        CloseHandle(writer); if (!ok) { CloseHandle(reader); reader=nullptr; return false; } return true;
    }
    void drain(std::string &out) {
        DWORD avail=0,read=0; char buf[1024];
        while (PeekNamedPipe(reader,nullptr,0,nullptr,&avail,nullptr) && avail) {
            if (!ReadFile(reader,buf,std::min<DWORD>(avail,sizeof(buf)),&read,nullptr) || !read) break;
            if (out.size()<65536) out.append(buf,read);
        }
    }
    bool finished() const { return process.hProcess && WaitForSingleObject(process.hProcess,0)==WAIT_OBJECT_0; }
    bool wait(unsigned ms,std::string &output) {
        auto until=Clock::now()+std::chrono::milliseconds(ms);
        while (Clock::now()<until && !stopping) { drain(output); if (finished()) { drain(output); DWORD code=1; GetExitCodeProcess(process.hProcess,&code); return code==0; } Sleep(10); }
        return false;
    }
    void close() {
        if (process.hProcess) { if (!finished()) { TerminateProcess(process.hProcess,1); WaitForSingleObject(process.hProcess,1000); } CloseHandle(process.hProcess); CloseHandle(process.hThread); process={}; }
        if (reader) { CloseHandle(reader); reader=nullptr; }
    }
    ~Child() { close(); }
};
static bool command(const std::vector<std::string> &args,std::string &out,unsigned timeout=10000) {
    Child c; return c.start(args) && c.wait(timeout,out);
}
static bool safe_serial(const std::string &s) {
    if (s.empty() || s.size()>128) return false;
    return std::all_of(s.begin(),s.end(),[](unsigned char c){return std::isalnum(c) || c=='-' || c=='_' || c=='.' || c==':';});
}
struct UsbSession {
    std::string adb, serial, port, token, remote, pid;
    Child receiver;
    std::vector<std::string> args(std::initializer_list<std::string> rest) const {
        std::vector<std::string> a{adb,"-s",serial}; a.insert(a.end(),rest); return a;
    }
    ~UsbSession() {
        // This process may be blocked in accept if startup failed: verify the
        // unguessable session token in its command line before signaling it.
        bool was_stopping=stopping.exchange(false);
        std::string out;
        if (!pid.empty() && !token.empty()) {
            std::string script="if tr '\\000' ' ' < /proc/"+pid+"/cmdline 2>/dev/null | grep -F -q '"+token+"'; then kill "+pid+"; fi";
            command(args({"shell",script}),out,3000);
        }
        receiver.close();
        if (!port.empty()) {
            out.clear();
            if (command(args({"forward","--list"}),out,3000)) {
                std::istringstream lines(out); std::string line;
                while (std::getline(lines,line)) { std::istringstream fields(line); std::string a,b,c,extra; fields>>a>>b>>c>>extra;
                    if (a==serial && b=="tcp:"+port && c=="localabstract:phoneaudio" && extra.empty()) { out.clear(); command(args({"forward","--remove","tcp:"+port}),out,3000); break; }
                }
            }
        }
        if (!remote.empty()) { out.clear(); command(args({"shell","rm -f "+remote}),out,3000); }
        stopping=was_stopping;
    }
};
static int usb(const char *requested, bool keep_speakers) {
    UsbSession session; char path[MAX_PATH]{};
    if (!SearchPathA(nullptr,"adb.exe",nullptr,MAX_PATH,path,nullptr)) { fprintf(stderr,"usb: adb.exe not found on PATH\n"); return 1; }
    session.adb=path; std::string out;
    if (!command({session.adb,"devices"},out,5000)) { fprintf(stderr,"usb: adb devices failed\n"); return 1; }
    std::istringstream lines(out); std::string line; std::vector<std::string> devices;
    while (std::getline(lines,line)) { std::istringstream fields(line); std::string id,state; fields>>id>>state; if (state=="device" && safe_serial(id)) devices.push_back(id); }
    if (requested) { if (!safe_serial(requested) || std::find(devices.begin(),devices.end(),requested)==devices.end()) { fprintf(stderr,"usb: selected serial is not an authorized device\n"); return 1; } session.serial=requested; }
    else if (devices.size()==1) session.serial=devices[0];
    else { fprintf(stderr,"usb: select one authorized device with --serial (found %zu)\n",devices.size()); return 1; }
    DWORD len=GetModuleFileNameA(nullptr,path,MAX_PATH); if (!len || len>=MAX_PATH) { fprintf(stderr,"usb: cannot locate executable\n"); return 1; }
    std::string dex(path); auto slash=dex.find_last_of("\\/"); dex=dex.substr(0,slash+1)+"receiver.dex";
    if (GetFileAttributesA(dex.c_str())==INVALID_FILE_ATTRIBUTES) { fprintf(stderr,"usb: receiver.dex missing next to executable\n"); return 1; }
    unsigned char random[16]; if (BCryptGenRandom(nullptr,random,sizeof random,BCRYPT_USE_SYSTEM_PREFERRED_RNG)<0) return 1;
    static const char hex[]="0123456789abcdef"; session.token="pab"; for (auto b:random) { session.token+=hex[b>>4]; session.token+=hex[b&15]; }
    session.remote="/data/local/tmp/"+session.token+".dex";
    out.clear(); if (!command(session.args({"push",dex,session.remote}),out,15000)) { fprintf(stderr,"usb: adb push failed: %s\n",out.c_str()); return 1; }
    out.clear(); if (!command(session.args({"forward","tcp:0","localabstract:phoneaudio"}),out,5000)) { fprintf(stderr,"usb: adb forward failed: %s\n",out.c_str()); return 1; }
    { std::istringstream p(out); p>>session.port; }
    if (session.port.empty() || session.port.size()>5 || !std::all_of(session.port.begin(),session.port.end(),[](unsigned char c){return std::isdigit(c);}) || std::stoul(session.port)>65535 || session.port=="0") { session.port.clear(); fprintf(stderr,"usb: invalid forwarded port\n"); return 1; }
    std::string launch="echo PHONE_AUDIO_PID=$$; export CLASSPATH="+session.remote+"; exec app_process / com.phoneaudio.Receiver "+session.token;
    if (!session.receiver.start(session.args({"shell",launch}))) { fprintf(stderr,"usb: failed to start adb shell\n"); return 1; }
    out.clear(); auto deadline=Clock::now()+std::chrono::seconds(10);
    while (!stopping && Clock::now()<deadline) {
        session.receiver.drain(out); auto pos=out.find("PHONE_AUDIO_PID=");
        if (pos!=std::string::npos && session.pid.empty()) { pos+=16; size_t end=pos; while (end<out.size() && std::isdigit(static_cast<unsigned char>(out[end]))) ++end; if (end>pos && end<out.size()) session.pid=out.substr(pos,end-pos); }
        if (out.find("PHONE_AUDIO_READY")!=std::string::npos && !session.pid.empty()) break;
        if (session.receiver.finished()) break;
        Sleep(20);
    }
    if (stopping || out.find("PHONE_AUDIO_READY")==std::string::npos || session.pid.empty()) { fprintf(stderr,"usb: receiver failed to become ready: %s\n",out.c_str()); return 1; }
    SOCKET sock=socket(AF_INET,SOCK_STREAM,IPPROTO_TCP); if (sock==INVALID_SOCKET) return 1;
    sockaddr_in addr{}; addr.sin_family=AF_INET; addr.sin_port=htons(static_cast<u_short>(std::stoul(session.port))); addr.sin_addr.s_addr=htonl(INADDR_LOOPBACK);
    if (connect(sock,reinterpret_cast<sockaddr*>(&addr),sizeof(addr))==SOCKET_ERROR) { fprintf(stderr,"usb: TCP connect failed (%d)\n",WSAGetLastError()); closesocket(sock); return 1; }
    DWORD timeout=1000; setsockopt(sock,SOL_SOCKET,SO_SNDTIMEO,reinterpret_cast<char*>(&timeout),sizeof(timeout));
    BOOL nodelay=TRUE; setsockopt(sock,IPPROTO_TCP,TCP_NODELAY,reinterpret_cast<char*>(&nodelay),sizeof(nodelay));
    if (keep_speakers) puts("Speakers: kept unmuted (--keep-speakers)");
    puts("USB connected. Ctrl+C to stop.");
    SpeakerMuteGuard mute(keep_speakers);
    mute.set_client_connected(true);
    AudioQueue queue; std::thread audio(capture,std::ref(queue),std::ref(mute));
    auto start=Clock::now(), next=start; uint32_t seq=0; int result=0;
    while (!stopping && !session.receiver.finished()) {
        auto now=Clock::now(); if (now<next) { Sleep(1); continue; }
        if (now-next>std::chrono::milliseconds(40)) next=now;
        next+=std::chrono::milliseconds(10);
        std::array<int16_t,PA_USB_SAMPLE_FRAMES*2> samples{}; queue.pop(samples);
        unsigned char bytes[PA_HEADER_BYTES+PA_PCM_10MS_BYTES]; pa_header_t h{PA_MAGIC,PA_VERSION,0,seq++,static_cast<uint32_t>(micros(start)),PA_PCM_10MS_BYTES,PA_USB_SAMPLE_FRAMES}; pa_pack_header(bytes,&h);
        for (size_t i=0;i<samples.size();++i) pa_write_le16(bytes+PA_HEADER_BYTES+i*2,static_cast<uint16_t>(samples[i]));
        size_t sent=0; while (sent<sizeof(bytes) && !stopping) { int n=send(sock,reinterpret_cast<char*>(bytes+sent),static_cast<int>(sizeof(bytes)-sent),0); if (n<=0) { result=1; break; } sent+=n; }
        if (result) { fprintf(stderr,"usb: connection lost (%d)\n",WSAGetLastError()); break; }
        out.clear(); session.receiver.drain(out);
    }
    if (!stopping && session.receiver.finished()) { fprintf(stderr,"usb: receiver exited\n"); result=1; }
    mute.set_client_connected(false);
    shutdown(sock,SD_BOTH); closesocket(sock); stopping=true; audio.join(); fprintf(stderr,"capture: dropped %llu sample frames due to queue overflow\n",static_cast<unsigned long long>(queue.overflow)); return result;
}
