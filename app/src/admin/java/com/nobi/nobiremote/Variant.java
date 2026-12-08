package com.nobi.nobiremote;

/** Compile-time variant: this build is the Admin app (main phone only). */
public final class Variant {
    public static final String ROLE = Prefs.ROLE_ADMIN;
    public static final boolean IS_ADMIN = true;
    public static final String APP_NAME = "NobiRemote Admin";

    private Variant() {}
}
