// fufkey.exe: push-to-talk helper for Fufcord.
// Watches ONE key (the virtual-key number given as the first argument) and prints "1" when it
// goes down and "0" when it comes up. It never looks at any other key and never records anything.
// Second argument: the Fufcord process id; the helper quits when Fufcord does.
#include <windows.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>

int main(int argc, char** argv) {
  if (argc > 1 && !strcmp(argv[1], "--version")) { puts("fufkey 1"); return 0; }
  int vk = argc > 1 ? atoi(argv[1]) : 0;
  if (vk < 1 || vk > 255) { fputs("usage: fufkey <virtual-key 1-255> [parent pid]\n", stderr); return 2; }
  HANDLE parent = NULL;
  if (argc > 2) parent = OpenProcess(SYNCHRONIZE, FALSE, (DWORD)strtoul(argv[2], NULL, 10));
  setvbuf(stdout, NULL, _IONBF, 0);
  puts("ready");
  bool down = false;
  for (;;) {
    bool now = (GetAsyncKeyState(vk) & 0x8000) != 0;
    if (now != down) { down = now; if (puts(down ? "1" : "0") < 0) return 0; }   // Fufcord closed the pipe
    if (parent) { if (WaitForSingleObject(parent, 15) != WAIT_TIMEOUT) return 0; }
    else Sleep(15);
  }
}
