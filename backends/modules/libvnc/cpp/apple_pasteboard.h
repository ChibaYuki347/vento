// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

// The clipboard of a Mac. macOS Screen Sharing ignores RFB's own clipboard
// messages both ways, and has messages of its own that carry UTF-8.
//
// Apple documents none of them. The layouts are as described by
// JustCodePL/ssh-tunnel-manager (MIT), whose authors measured them.

#ifndef VENTO_APPLE_PASTEBOARD_H
#define VENTO_APPLE_PASTEBOARD_H

#include <stdbool.h>

#include <rfb/rfbclient.h>

/* Given text copied on the Mac, on the thread that handles its messages. */
typedef void (*vento_apple_text)(rfbClient *cl, const char *utf8);

/* Once per process, before any connection: takes the messages a Mac sends. */
void vento_apple_register(vento_apple_text onText);

/* Whether the far end is a Mac's own server, by the login it was given. */
bool vento_apple_is_mac(const rfbClient *cl);

/* Asks to be told of copies there. Only after the login: a Mac drops a
   connection that asks earlier. */
rfbBool vento_apple_start(rfbClient *cl);

/* Makes `utf8` the Mac's clipboard. */
rfbBool vento_apple_send(rfbClient *cl, const char *utf8);

#endif
