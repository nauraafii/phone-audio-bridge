// Test-only ADB double, never included in the distribution.
#include <winsock2.h>
#include <windows.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <string>
int main(int argc,char **argv) {
    const char *root=getenv("PAB_FAKE_ADB_ROOT"); if (!root) return 2;
    std::string dir=root, action; for (int i=1;i<argc;++i) { if (i>1) action+=' '; action+=argv[i]; }
    { std::ofstream log(dir+"/calls",std::ios::app); log<<action<<"\n"; }
    if (argc==2 && !strcmp(argv[1],"devices")) { puts("List of devices attached\nfake123\tdevice"); return 0; }
    if (argc<4 || strcmp(argv[1],"-s") || strcmp(argv[2],"fake123")) return 2;
    if (!strcmp(argv[3],"push")) return 0;
    WSADATA w{}; WSAStartup(MAKEWORD(2,2),&w);
    if (!strcmp(argv[3],"forward")) {
        if (argc>=5 && !strcmp(argv[4],"tcp:0")) {
            SOCKET s=socket(AF_INET,SOCK_STREAM,IPPROTO_TCP); sockaddr_in a{}; a.sin_family=AF_INET; a.sin_addr.s_addr=htonl(INADDR_LOOPBACK); a.sin_port=0;
            if (bind(s,reinterpret_cast<sockaddr*>(&a),sizeof(a))) return 3; int n=sizeof(a); getsockname(s,reinterpret_cast<sockaddr*>(&a),&n); unsigned port=ntohs(a.sin_port); closesocket(s);
            std::ofstream f(dir+"/port"); f<<port; f.close(); printf("%u\n",port); return 0;
        }
        if (argc>=5 && !strcmp(argv[4],"--list")) { std::ifstream f(dir+"/port"); unsigned p=0; f>>p; printf("fake123 tcp:%u localabstract:phoneaudio\n",p); return 0; }
        if (argc>=5 && !strcmp(argv[4],"--remove")) { std::ofstream(dir+"/removed")<<"yes"; return 0; }
    }
    if (!strcmp(argv[3],"shell") && argc>=5) {
        if (strstr(argv[4],"PHONE_AUDIO_PID")) {
            puts("PHONE_AUDIO_PID=42"); fflush(stdout);
            if (getenv("PAB_FAKE_FAIL_READY")) return 1;
            unsigned port=0; std::ifstream(dir+"/port")>>port;
            SOCKET s=socket(AF_INET,SOCK_STREAM,IPPROTO_TCP); sockaddr_in a{}; a.sin_family=AF_INET; a.sin_addr.s_addr=htonl(INADDR_LOOPBACK); a.sin_port=htons(static_cast<u_short>(port));
            if (bind(s,reinterpret_cast<sockaddr*>(&a),sizeof(a)) || listen(s,1)) return 4;
            puts("PHONE_AUDIO_READY"); fflush(stdout); SOCKET client=accept(s,nullptr,nullptr); if (client==INVALID_SOCKET) return 5;
            char data[4096]; std::ofstream output(dir+"/pcm",std::ios::binary); int n;
            while ((n=recv(client,data,sizeof(data),0))>0) { output.write(data,n); output.flush(); }
            closesocket(client); closesocket(s); return 0;
        }
        return 0;
    }
    return 2;
}
