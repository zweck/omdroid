#define _GNU_SOURCE
#include <errno.h>
#include <locale.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wchar.h>
#include <wayland-client.h>
#include "virtual-keyboard-unstable-v1-client-protocol.h"

/* Text belongs on printable evdev codes. Chromium treats Escape/Tab/modifier
 * codes specially even when a virtual keyboard assigns them Unicode keysyms. */
static const uint32_t printable[] = {
    2,3,4,5,6,7,8,9,10,11,12,13,16,17,18,19,20,21,22,23,24,25,26,27,
    30,31,32,33,34,35,36,37,38,39,40,41,43,44,45,46,47,48,49,50,51,52,53
};
static const struct { const char *name; uint32_t code; } control[] = {
    {"BackSpace",14}, {"Delete",111}, {"Return",28}, {"Tab",15}, {"Escape",1},
    {"Home",102}, {"End",107}, {"Left",105}, {"Right",106}, {"Up",103},
    {"Down",108}, {"Prior",104}, {"Next",109}, {"space",57}
};
struct client {
    struct wl_display *display;
    struct wl_seat *seat;
    struct zwp_virtual_keyboard_manager_v1 *manager;
    struct zwp_virtual_keyboard_v1 *keyboard;
};
static void global(void *data, struct wl_registry *registry, uint32_t name,
                   const char *interface, uint32_t version) {
    struct client *c = data;
    if (!strcmp(interface, "wl_seat") && !c->seat)
        c->seat = wl_registry_bind(registry, name, &wl_seat_interface, version < 7 ? version : 7);
    if (!strcmp(interface, "zwp_virtual_keyboard_manager_v1"))
        c->manager = wl_registry_bind(registry, name, &zwp_virtual_keyboard_manager_v1_interface, 1);
}
static void removed(void *data, struct wl_registry *registry, uint32_t name) {
    (void)data; (void)registry; (void)name;
}
static const struct wl_registry_listener listener = {global, removed};
static int stroke(struct client *c, uint32_t code) {
    zwp_virtual_keyboard_v1_key(c->keyboard, 0, code, WL_KEYBOARD_KEY_STATE_PRESSED);
    zwp_virtual_keyboard_v1_key(c->keyboard, 0, code, WL_KEYBOARD_KEY_STATE_RELEASED);
    return wl_display_get_error(c->display) ? -1 : 0;
}
static int keymap(struct client *c, const uint32_t *points, size_t count) {
    char *map = NULL;
    size_t size = 0;
    FILE *stream = open_memstream(&map, &size);
    if (!stream) return -1;
    fputs("xkb_keymap { xkb_keycodes { minimum=8; maximum=255;", stream);
    for (size_t i=0;i<sizeof(control)/sizeof(control[0]);i++)
        fprintf(stream, "<C%02zu>=%u;", i, control[i].code + 8);
    for (size_t i=0;i<count;i++) fprintf(stream, "<T%02zu>=%u;", i, printable[i] + 8);
    fputs("}; xkb_types { type \"ONE_LEVEL\" { modifiers=None; level_name[Level1]=\"Any\"; }; };"
          "xkb_compatibility {}; xkb_symbols {", stream);
    for (size_t i=0;i<sizeof(control)/sizeof(control[0]);i++)
        fprintf(stream, "key <C%02zu> { [%s] };", i, control[i].name);
    for (size_t i=0;i<count;i++)
        fprintf(stream, "key <T%02zu> { [0x%08x] };", i, points[i] < 256 ? points[i] : 0x01000000 | points[i]);
    fputs("}; };", stream);
    if (fclose(stream)) { free(map); return -1; }
    int fd = memfd_create("omdroid-ime-keymap", MFD_CLOEXEC);
    int result = -1;
    if (fd >= 0 && ftruncate(fd, size + 1) == 0 && write(fd, map, size + 1) == (ssize_t)(size + 1)) {
        zwp_virtual_keyboard_v1_keymap(c->keyboard, WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1, fd, size + 1);
        result = wl_display_roundtrip(c->display) < 0 ? -1 : 0;
    }
    if (fd >= 0) close(fd);
    free(map);
    return result;
}
static int control_code(uint32_t point) {
    if (point == '\n' || point == '\r') return 28;
    if (point == '\t') return 15;
    return -1;
}
static int number(const char *value) {
    char *end;
    errno = 0;
    long n = strtol(value, &end, 10);
    return errno || *end || !*value || n < 0 || n > 4096 ? -1 : (int)n;
}
int main(int argc, char **argv) {
    int before = 0, after = 0, named = -1, result = 1;
    if (argc != 3) return 1;
    if (!strcmp(argv[1], "--key")) {
        for (size_t i=0;i<sizeof(control)/sizeof(control[0]);i++)
            if (!strcmp(argv[2], control[i].name)) named = control[i].code;
        if (named < 0) return 1;
    } else {
        before = number(argv[1]); after = number(argv[2]);
        if (before < 0 || after < 0) return 1;
    }
    char bytes[32769];
    size_t length = fread(bytes, 1, sizeof(bytes), stdin);
    if (ferror(stdin) || length == sizeof(bytes) || memchr(bytes, 0, length)) return 1;
    if (!setlocale(LC_CTYPE, "C.UTF-8")) return 1;
    uint32_t text[8192]; size_t used = 0, offset = 0;
    mbstate_t state = {0};
    while (offset < length) {
        wchar_t point;
        size_t n = mbrtowc(&point, bytes + offset, length - offset, &state);
        if (!n || n == (size_t)-1 || n == (size_t)-2 || point > 0x10ffff ||
            (point >= 0xd800 && point <= 0xdfff) || used == 8192 ||
            (point < 32 && control_code(point) < 0)) return 1;
        text[used++] = point; offset += n;
    }
    struct client c = {0};
    c.display = wl_display_connect(NULL);
    if (!c.display) return 1;
    struct wl_registry *registry = wl_display_get_registry(c.display);
    wl_registry_add_listener(registry, &listener, &c);
    if (wl_display_roundtrip(c.display) < 0 || !c.manager || !c.seat) goto done;
    c.keyboard = zwp_virtual_keyboard_manager_v1_create_virtual_keyboard(c.manager, c.seat);
    if (keymap(&c, NULL, 0)) goto done;
    if (named >= 0 && stroke(&c, named)) goto done;
    for (int i=0;i<before;i++) if (stroke(&c, 14)) goto done;
    for (int i=0;i<after;i++) if (stroke(&c, 111)) goto done;
    offset = 0;
    while (offset < used) {
        uint32_t points[sizeof(printable)/sizeof(printable[0])];
        size_t count = 0, end = offset;
        for (;end<used;end++) {
            if (control_code(text[end]) >= 0) continue;
            size_t j=0; while (j<count && points[j]!=text[end]) j++;
            if (j<count) continue;
            if (count==sizeof(points)/sizeof(points[0])) break;
            points[count++] = text[end];
        }
        if (keymap(&c, points, count)) goto done;
        for (;offset<end;offset++) {
            int key = control_code(text[offset]);
            if (key < 0) {
                size_t j=0; while (j<count && points[j]!=text[offset]) j++;
                if (j==count) goto done;
                key = printable[j];
            }
            if (stroke(&c, key)) goto done;
        }
        if (wl_display_roundtrip(c.display) < 0) goto done;
    }
    if (wl_display_roundtrip(c.display) >= 0) result = 0;
done:
    if (c.keyboard) zwp_virtual_keyboard_v1_destroy(c.keyboard);
    if (c.manager) zwp_virtual_keyboard_manager_v1_destroy(c.manager);
    if (c.seat) wl_seat_destroy(c.seat);
    wl_registry_destroy(registry);
    wl_display_flush(c.display);
    wl_display_disconnect(c.display);
    return result;
}
