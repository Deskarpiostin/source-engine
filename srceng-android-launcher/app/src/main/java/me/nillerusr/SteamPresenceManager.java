package me.nillerusr;

import android.content.Context;
import android.os.Build;
import android.util.Base64;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

/**
 * Android-facing lifecycle and encrypted Steam client credential storage.
 * JavaSteam itself is kept behind reflection so the minSdk-23 launcher can
 * still load on older Android versions.
 */
public final class SteamPresenceManager {
    private static final String TAG = "SteamPresence";
    private static final String PREFS = "steam_presence";
    private static final String PREF_ACCOUNT_ID = "account_id";
    private static final String PREF_USERNAME = "username";
    private static final String PREF_TOKEN = "token_ciphertext";
    private static final String PREF_IV = "token_iv";
    private static final String PREF_LOGIN_ID = "login_id";
    private static final String KEY_ALIAS = "com.valvesoftware.source.tf2.steam_presence";

    private static final Object LOCK = new Object();
    private static Object activeSession;
    private static boolean activeSessionIsSetup;

    private SteamPresenceManager() { }

    public interface Listener {
        default void onStatus(String message) { }
        default void onReady(String steamId) { }
        default void onError(String message) { }
        default void onGuardCodeRequired(boolean deviceCode, String message,
                                         boolean previousCodeWasIncorrect) { }
        default void onDeviceConfirmationRequired() { }
    }

    static final class Credentials {
        final String accountId;
        final String username;
        final String refreshToken;

        Credentials(String accountId, String username, String refreshToken) {
            this.accountId = accountId;
            this.username = username;
            this.refreshToken = refreshToken;
        }
    }

    public static boolean hasStoredCredentials(Context context) {
        String linkedId = SteamAuthActivity.getLinkedSteamId(context);
        if (linkedId == null || linkedId.length() == 0) {
            return false;
        }
        android.content.SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return linkedId.equals(prefs.getString(PREF_ACCOUNT_ID, null))
                && prefs.contains(PREF_TOKEN) && prefs.contains(PREF_IV)
                && prefs.contains(PREF_USERNAME);
    }

    /** Starts the one-time username/password Steam client authentication flow. */
    public static void startCredentialSetup(Context context, String username, String password,
                                            Listener listener) {
        if (listener == null) {
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            listener.onError("Steam sign-in requires Android 8.0 (API 26) or newer. The game and launcher remain supported on older Android versions.");
            return;
        }
        if (username == null || username.trim().length() == 0 || password == null || password.length() == 0) {
            listener.onError("Enter your Steam account username and password.");
            return;
        }

        stopActiveSession();
        String linkedId = SteamAuthActivity.getLinkedSteamId(context);
        startSession(context, linkedId, username.trim(), null, password, true, listener);
    }

    /** Starts Steam presence when the native game thread is launched. */
    public static void startForGame(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Log.i(TAG, "Game presence skipped: Android API < 26");
            return;
        }
        if (!hasStoredCredentials(context)) {
            Log.i(TAG, "Game presence skipped: no stored Steam client credentials");
            return;
        }

        Credentials credentials;
        try {
            credentials = readCredentials(context);
        } catch (Exception e) {
            Log.e(TAG, "Could not decrypt saved Steam credentials", e);
            clearStoredCredentials(context);
            return;
        }

        String linkedId = SteamAuthActivity.getLinkedSteamId(context);
        if (credentials == null || linkedId == null || !linkedId.equals(credentials.accountId)) {
            return;
        }

        synchronized (LOCK) {
            if (activeSession != null && !activeSessionIsSetup) {
                Log.i(TAG, "Game presence already has an active session");
                return;
            }
        }
        Log.i(TAG, "Starting Steam game presence for account " + credentials.accountId);
        stopActiveSession();
        startSession(context, credentials.accountId, credentials.username,
                credentials.refreshToken, null, false, null);
    }

    /** Stops the live Steam connection when SDLActivity is destroyed. */
    public static void stopForGame() {
        stopActiveSession();
    }

    /** Cancels credential authentication when its Activity is closed. */
    public static void cancelSetup() {
        synchronized (LOCK) {
            if (!activeSessionIsSetup) {
                return;
            }
        }
        stopActiveSession();
    }

    /** Supplies a Steam Guard code to the active credential authentication session. */
    public static void submitGuardCode(String code) {
        if (code == null || code.trim().length() == 0) {
            return;
        }
        Object session;
        synchronized (LOCK) {
            session = activeSession;
        }
        if (session == null) {
            return;
        }
        try {
            Method submit = session.getClass().getMethod("submitGuardCode", String.class);
            submit.invoke(session, code.trim());
        } catch (Exception e) {
            Log.w(TAG, "Could not submit Steam Guard code", e);
        }
    }

    /** Removes the reusable client token when the linked Steam account is signed out. */
    public static void clearStoredCredentials(Context context) {
        stopActiveSession();
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply();
        try {
            KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS);
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not remove the Steam token encryption key", e);
        }
    }

    /** A stable, per-install login ID so the Steam app and this client can coexist. */
    static int getLoginId(Context context) {
        android.content.SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int loginId = prefs.getInt(PREF_LOGIN_ID, 0);
        if (loginId == 0) {
            loginId = new java.security.SecureRandom().nextInt(Integer.MAX_VALUE - 1) + 1;
            prefs.edit().putInt(PREF_LOGIN_ID, loginId).apply();
        }
        return loginId;
    }

    private static void startSession(Context context, String accountId, String username,
                                     String refreshToken, String password,
                                     boolean setup, Listener listener) {
        try {
            Class<?> type = Class.forName("me.nillerusr.SteamPresenceSession");
            Constructor<?> constructor = type.getConstructor(Context.class, String.class,
                    String.class, String.class, String.class, boolean.class, Listener.class);
            Object session = constructor.newInstance(context.getApplicationContext(), accountId,
                    username, refreshToken, password, setup, listener);
            synchronized (LOCK) {
                activeSession = session;
                activeSessionIsSetup = setup;
            }
            type.getMethod("start").invoke(session);
        } catch (Exception e) {
            Log.e(TAG, "Could not start Steam presence", e);
            if (listener != null) {
                listener.onError("Could not start Steam authentication: " + rootMessage(e));
            }
        }
    }

    /** Called by a session worker when its callback loop exits. */
    static void sessionFinished(Object session) {
        synchronized (LOCK) {
            if (activeSession == session) {
                activeSession = null;
                activeSessionIsSetup = false;
            }
        }
    }

    private static void stopActiveSession() {
        Object session;
        synchronized (LOCK) {
            session = activeSession;
            activeSession = null;
            activeSessionIsSetup = false;
        }
        if (session == null) {
            return;
        }
        try {
            Method stop = session.getClass().getMethod("stop");
            stop.invoke(session);
        } catch (Exception e) {
            Log.w(TAG, "Could not stop Steam presence cleanly", e);
        }
    }

    private static String rootMessage(Throwable error) {
        if (error == null) {
            return "Unknown error";
        }
        Throwable current = error;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.length() == 0
                ? current.getClass().getSimpleName() : message;
    }

    static void saveCredentials(Context context, String accountId, String username,
                                String refreshToken) throws Exception {
        if (accountId == null || username == null || refreshToken == null
                || refreshToken.length() == 0) {
            throw new IllegalArgumentException("Steam did not return reusable login credentials.");
        }

        SecretKey key = getOrCreateKey();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        byte[] ciphertext = cipher.doFinal(refreshToken.getBytes(StandardCharsets.UTF_8));

        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(PREF_ACCOUNT_ID, accountId)
                .putString(PREF_USERNAME, username)
                .putString(PREF_IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .putString(PREF_TOKEN, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                .apply();
    }

    static Credentials readCredentials(Context context) throws Exception {
        android.content.SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String accountId = prefs.getString(PREF_ACCOUNT_ID, null);
        String username = prefs.getString(PREF_USERNAME, null);
        String encodedIv = prefs.getString(PREF_IV, null);
        String encodedToken = prefs.getString(PREF_TOKEN, null);
        if (accountId == null || username == null || encodedIv == null || encodedToken == null) {
            return null;
        }

        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        SecretKey key = (SecretKey) keyStore.getKey(KEY_ALIAS, null);
        if (key == null) {
            throw new IllegalStateException("Steam token encryption key is missing.");
        }

        byte[] iv = Base64.decode(encodedIv, Base64.NO_WRAP);
        byte[] ciphertext = Base64.decode(encodedToken, Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        String refreshToken = new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        return new Credentials(accountId, username, refreshToken);
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (keyStore.containsAlias(KEY_ALIAS)) {
            return (SecretKey) keyStore.getKey(KEY_ALIAS, null);
        }

        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build();
        generator.init(spec);
        return generator.generateKey();
    }
}
