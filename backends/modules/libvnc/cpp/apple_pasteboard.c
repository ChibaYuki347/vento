// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

#include "apple_pasteboard.h"

#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <zlib.h>

#include <vento/log.h>
#include <vento/text.h>

#define TAG "LibVnc"
#define LOGI(...) vento_log(VENTO_LOG_INFO, TAG, __VA_ARGS__)

/* The security type of a login with a Mac's user name and password. */
#define APPLE_LOGIN 30

/* From the client. */
#define MSG_FETCH 0x0b
#define MSG_AUTO 0x15
#define MSG_VIEWER_INFO 0x21
/* From the server. */
#define MSG_STATUS 0x14
/* Both ways. */
#define MSG_PASTEBOARD 0x1f

#define STATUS_CHANGED 2
/* On a fetch and on what answers it: the names of what there is, without it. */
#define FLAG_PROMISES 1
#define HEADER 16

/* A larger archive (it has every form of what was copied) is skipped. */
#define MAX_ARCHIVE (16u << 20)

static const char textFlavour[] = "public.utf8-plain-text";

static vento_apple_text deliver;

static uint32_t get32(const uint8_t *p) {
    return (uint32_t) p[0] << 24 | (uint32_t) p[1] << 16 | (uint32_t) p[2] << 8 | p[3];
}

static uint8_t *put32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t) (v >> 24);
    p[1] = (uint8_t) (v >> 16);
    p[2] = (uint8_t) (v >> 8);
    p[3] = (uint8_t) v;
    return p + 4;
}

static uint8_t *putCounted(uint8_t *p, const char *data, size_t n) {
    p = put32(p, (uint32_t) n);
    memcpy(p, data, n);
    return p + n;
}

bool vento_apple_is_mac(const rfbClient *cl) {
    return cl->authScheme == APPLE_LOGIN;
}

static rfbBool fetch(rfbClient *cl, uint8_t flags) {
    const uint8_t msg[8] = {MSG_FETCH, flags};
    return WriteToRFBServer(cl, (const char *) msg, sizeof msg);
}

rfbBool vento_apple_start(rfbClient *cl) {
    /* What this viewer is, of which only the messages it takes matter: a bit
       for each, the first in the top bit. Without the status message's the Mac
       never says that something was copied. */
    uint8_t info[66] = {MSG_VIEWER_INFO, 0, 0, sizeof info - 4};
    info[34 + MSG_STATUS / 8] = 0x80 >> (MSG_STATUS % 8);
    const uint8_t automatic[8] = {MSG_AUTO, 0, 0, 1};
    return WriteToRFBServer(cl, (const char *) info, sizeof info)
           && WriteToRFBServer(cl, (const char *) automatic, sizeof automatic);
}

rfbBool vento_apple_send(rfbClient *cl, const char *utf8) {
    const size_t n = strlen(utf8);
    if (n > MAX_ARCHIVE / 2) {
        return TRUE;
    }
    /* One item: a count of flavours, then for each its name, a word that is
       zero, a count of tags and its data. */
    const size_t plain = 4 + 4 + strlen(textFlavour) + 4 + 4 + 4 + n;
    uint8_t *archive = malloc(plain);
    const size_t room = compressBound((uLong) plain) + 64;
    uint8_t *msg = calloc(1, HEADER + room);
    z_stream z = {0};
    if (!archive || !msg || deflateInit(&z, Z_DEFAULT_COMPRESSION) != Z_OK) {
        free(archive);
        free(msg);
        return TRUE;
    }
    uint8_t *p = put32(archive, 1);
    p = putCounted(p, textFlavour, strlen(textFlavour));
    p = put32(p, 0);
    p = put32(p, 0);
    putCounted(p, utf8, n);

    /* Flushed and not finished, as the Mac's own are: it ignores one that
       ends. */
    z.next_in = archive;
    z.avail_in = (uInt) plain;
    z.next_out = msg + HEADER;
    z.avail_out = (uInt) room;
    const int result = deflate(&z, Z_SYNC_FLUSH);
    const size_t packed = room - z.avail_out;
    const bool whole = result == Z_OK && z.avail_in == 0 && z.avail_out > 0;
    deflateEnd(&z);
    free(archive);

    rfbBool ok = TRUE;
    if (whole) {
        msg[0] = MSG_PASTEBOARD;
        put32(msg + 8, (uint32_t) plain);
        put32(msg + 12, (uint32_t) packed);
        ok = WriteToRFBServer(cl, (const char *) msg, (unsigned) (HEADER + packed));
        LOGI("clipboard to the Mac: %zu bytes", n);
    }
    free(msg);
    return ok;
}

/* ---- what the Mac sends ------------------------------------------------- */

typedef struct {
    const uint8_t *at;
    size_t left;
} Reader;

static bool take32(Reader *r, uint32_t *v) {
    if (r->left < 4) {
        return false;
    }
    *v = get32(r->at);
    r->at += 4;
    r->left -= 4;
    return true;
}

static bool takeCounted(Reader *r, const uint8_t **data, uint32_t *n) {
    if (!take32(r, n) || *n > r->left) {
        return false;
    }
    *data = r->at;
    r->at += *n;
    r->left -= *n;
    return true;
}

/* Finds the text in an archive: its data, which promises have none of. */
static bool findText(Reader r, const uint8_t **text, uint32_t *length) {
    uint32_t flavours;
    while (take32(&r, &flavours)) {
        /* Each takes some of what is left, so a made-up count ends there. */
        while (flavours-- > 0) {
            const uint8_t *name, *data;
            uint32_t nameLength, n, reserved, tags;
            if (!takeCounted(&r, &name, &nameLength) || !take32(&r, &reserved) || !take32(&r, &tags)) {
                return false;
            }
            while (tags-- > 0) {
                if (!takeCounted(&r, &data, &n) || !takeCounted(&r, &data, &n)) {
                    return false;
                }
            }
            if (!takeCounted(&r, &data, &n)) {
                return false;
            }
            if (nameLength == strlen(textFlavour) && memcmp(name, textFlavour, nameLength) == 0) {
                *text = data;
                *length = n;
                return true;
            }
        }
    }
    return false;
}

static rfbBool skip(rfbClient *cl, uint32_t n) {
    char buffer[4096];
    while (n > 0) {
        const uint32_t part = n < sizeof buffer ? n : (uint32_t) sizeof buffer;
        if (!ReadFromRFBServer(cl, buffer, part)) {
            return FALSE;
        }
        n -= part;
    }
    return TRUE;
}

/* The `size` bytes `packed` expands to, or NULL. */
static uint8_t *expand(const uint8_t *packed, uint32_t packedSize, uint32_t size) {
    uint8_t *archive = malloc(size);
    z_stream z = {0};
    if (!archive || inflateInit(&z) != Z_OK) {
        free(archive);
        return NULL;
    }
    z.next_in = (Bytef *) (uintptr_t) packed;
    z.avail_in = packedSize;
    z.next_out = archive;
    z.avail_out = size;
    inflate(&z, Z_SYNC_FLUSH);
    const bool whole = z.avail_out == 0;
    inflateEnd(&z);
    if (!whole) {
        free(archive);
        return NULL;
    }
    return archive;
}

/* FALSE only where the connection failed: an archive that makes no sense is
   not worth the session. */
static rfbBool takePasteboard(rfbClient *cl) {
    uint8_t header[HEADER] = {0};
    if (!ReadFromRFBServer(cl, (char *) header + 1, HEADER - 1)) {
        return FALSE;
    }
    const bool promises = header[2] & FLAG_PROMISES;
    const uint32_t size = get32(header + 8), packedSize = get32(header + 12);
    uint8_t *packed = NULL;
    if (size > 0 && packedSize > 0 && size <= MAX_ARCHIVE && packedSize <= MAX_ARCHIVE) {
        packed = malloc(packedSize);
    }
    if (!packed) {
        return skip(cl, packedSize);
    }
    if (!ReadFromRFBServer(cl, (char *) packed, packedSize)) {
        free(packed);
        return FALSE;
    }
    uint8_t *archive = expand(packed, packedSize, size);
    free(packed);
    const uint8_t *text = NULL;
    uint32_t n = 0;
    rfbBool ok = TRUE;
    if (!archive || !findText((Reader) {archive, size}, &text, &n)) {
        LOGI("the Mac's clipboard has no text for here");
    } else if (promises) {
        /* Only now, so that a picture is not fetched to be thrown away. */
        ok = fetch(cl, 0);
    } else if (n > 0 && n <= VENTO_MAX_CLIPBOARD) {
        char *utf8 = malloc((size_t) n + 1);
        if (utf8) {
            memcpy(utf8, text, n);
            utf8[n] = '\0';
            if (vento_utf8_valid(utf8)) {
                LOGI("clipboard from the Mac: %u bytes", (unsigned) n);
                deliver(cl, utf8);
            }
            free(utf8);
        }
    }
    free(archive);
    return ok;
}

static rfbBool takeStatus(rfbClient *cl) {
    uint8_t header[3], body[4] = {0};
    if (!ReadFromRFBServer(cl, (char *) header, sizeof header)) {
        return FALSE;
    }
    const uint32_t n = (uint32_t) header[1] << 8 | header[2];
    if (n < sizeof body) {
        return skip(cl, n);
    }
    if (!ReadFromRFBServer(cl, (char *) body, sizeof body) || !skip(cl, n - (uint32_t) sizeof body)) {
        return FALSE;
    }
    const int command = body[2] << 8 | body[3];
    return command == STATUS_CHANGED ? fetch(cl, FLAG_PROMISES) : TRUE;
}

/* FALSE makes the library end the session, which is also what a failed read
   comes to. */
static rfbBool onMessage(rfbClient *cl, rfbServerToClientMsg *msg) {
    if (!vento_apple_is_mac(cl)) {
        return FALSE;
    }
    switch (msg->type) {
        case MSG_STATUS:
            return takeStatus(cl);
        case MSG_PASTEBOARD:
            return takePasteboard(cl);
        default:
            return FALSE;
    }
}

void vento_apple_register(vento_apple_text onText) {
    static rfbClientProtocolExtension extension;
    deliver = onText;
    extension.handleMessage = onMessage;
    rfbClientRegisterExtension(&extension);
}
