// Takes pictures with the capture hardware in TCL TVs, which copies the screen without stalling a playing video.
// SkydiveChip.kt starts this through the TV's own adb, because only adb's shell user may use that hardware.
// Usage: tvcapture <port> <token>. Connects to Joyride on that loopback port and sends the token. Then each byte
// received asks for one picture: a 4-byte result (0 = success), followed by WIDTH * HEIGHT RGBA pixels on success.
// It ends when Joyride closes the connection. Built by scripts/build-tvcapture.sh without the NDK, so it declares
// the few libc functions it needs.
#define WIDTH 1280
#define HEIGHT 720
typedef unsigned int size_t;
int atoi(const char*);
size_t strlen(const char*);
int puts(const char*);
int socket(int, int, int);
int connect(int, const void*, unsigned);
int read(int, void*, size_t);
int write(int, const void*, size_t);
unsigned alarm(unsigned);
void* dlopen(const char*, int);
void* dlsym(void*, const char*);

// TCL's own wrapper. The crop is in 1920x1080 coordinates; it refuses copy-protected video.
typedef int (*capture_t)(int type, int x, int y, int w, int h, int out_w, int out_h, int format,
                         void* out, int size, int* written);
enum { VIDEO_AND_MENUS = 2, RGBA = 1 };

static struct { int result; unsigned char pixels[WIDTH * HEIGHT * 4]; } reply;

static int send_all(int fd, const void* data, size_t size) {
  for (const char* at = data; size;) {
    int n = write(fd, at, size);
    if (n <= 0) return 0;
    at += n;
    size -= n;
  }
  return 1;
}

int main(int argc, char** argv) {
  if (argc != 3) return 2;
  void* library = dlopen("/system_ext/lib/libthal_display.so", 2 /* RTLD_NOW */);
  if (!library) library = dlopen("/vendor/lib/libthal_display.so", 2);
  capture_t capture = library ? (capture_t)dlsym(library, "thal_display_capture") : 0;
  if (!capture) { puts("no capture library"); return 3; }
  int port = atoi(argv[1]), fd = socket(2 /* AF_INET */, 1 /* SOCK_STREAM */, 0);
  unsigned char address[16] = {2, 0, port >> 8, port, 127, 0, 0, 1};
  if (fd < 0 || connect(fd, address, sizeof address)) { puts("cannot reach Joyride"); return 4; }
  if (!send_all(fd, argv[2], strlen(argv[2]))) return 5;
  for (char request; read(fd, &request, 1) == 1;) {
    int written = 0;
    alarm(5);  // Never outlive a hung capture.
    reply.result = capture(VIDEO_AND_MENUS, 0, 0, 1920, 1080, WIDTH, HEIGHT, RGBA,
                           reply.pixels, sizeof reply.pixels, &written);
    if (!reply.result && written != sizeof reply.pixels) reply.result = -1;
    if (!send_all(fd, &reply, reply.result ? sizeof reply.result : sizeof reply)) return 6;
    alarm(0);
  }
  return 0;
}

// Bionic's startup code, normally supplied by the NDK.
void __libc_init(void*, void (*)(void), int (*)(int, char**), void*);
static void (*none[2])(void) = {(void (*)(void))-1, 0};
static struct { void *preinit, *init, *fini; } arrays = {none, none, none};
__attribute__((used)) static void begin(void* arguments) { __libc_init(arguments, 0, main, &arrays); }
__attribute__((naked)) void _start(void) { __asm__("mov r0, sp\n bic sp, sp, #7\n bl begin\n"); }
