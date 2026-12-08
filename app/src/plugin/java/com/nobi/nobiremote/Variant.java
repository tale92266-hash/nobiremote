package com.nobi.nobiremote;

/** Compile-time variant: this build is the Plugin app (second phone only). */
public final class Variant {
    public static final String ROLE = Prefs.ROLE_HOST;
    public static final boolean IS_ADMIN = false;
    public static final String APP_NAME = "NobiRemote Plugin";

    private Variant() {}
}
