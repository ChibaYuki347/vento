// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop.backend.glkvm;

import android.content.Context;

import net.pgaskin.remotedesktop.backend.Backend;
import net.pgaskin.remotedesktop.backend.BackendOption;
import net.pgaskin.remotedesktop.backend.BackendProvider;
import net.pgaskin.remotedesktop.backend.NativeBackend;

import java.util.List;
import java.util.Map;

/** The GL.iNet KVM backend: the module's crate, decoding with MediaCodec. */
public final class GlKvmProvider implements BackendProvider {

    /** A computer that sends no picture is said to over the session. */
    private static final NativeBackend.Hooks HOOKS = new NativeBackend.Hooks() {
        @Override
        public boolean statusWhileConnected() {
            return true;
        }
    };

    @Override
    public String id() {
        return GlKvmCatalog.ID;
    }

    @Override
    public String name() {
        return GlKvmCatalog.NAME;
    }

    @Override
    public String shortName() {
        return GlKvmCatalog.SHORT_NAME;
    }

    @Override
    public String description() {
        return GlKvmCatalog.DESCRIPTION;
    }

    @Override
    public int order() {
        return GlKvmCatalog.ORDER;
    }

    @Override
    public List<BackendOption> options() {
        return GlKvmCatalog.OPTIONS;
    }

    @Override
    public Backend create(Context context, String address, String userName, String password,
                          Map<String, String> options) {
        return new NativeBackend(context, "GlKvm", GlKvmCatalog.OPTIONS, new GlKvmNatives(),
                HOOKS, address, userName, password, options);
    }
}
