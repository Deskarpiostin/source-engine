package me.nillerusr;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.text.util.Linkify;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.webkit.CookieManager;
import com.valvesoftware.source.tf2.R;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.libsdl.app.SDLActivity;

/* JADX INFO: loaded from: classes.dex */
public class LauncherActivity extends Activity {
    private static final ExecutorService STEAM_PROFILE_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final long STEAM_PROFILE_RETRY_MS = 6L * 60L * 60L * 1000L;
    private boolean steamNameLookupInProgress;
    static EditText EnvEdit = null;
    public static String PKG_NAME = null;
    static final int REQUEST_PERMISSIONS = 42;
    static CheckBox check_updates;
    static EditText cmdArgs;
    static EditText res_height;
    static EditText res_width;
    static CheckBox useVolumeButtons;
    public SharedPreferences mPref;
    public static boolean can_write = true;
    static EditText GamePath = null;
    public static final int sdk = Integer.valueOf(Build.VERSION.SDK).intValue();

    public void applyPermissions(String[] permissions, int code) {
        List<String> requestPermissions = new ArrayList<>();
        for (int i = 0; i < permissions.length; i++) {
            if (checkSelfPermission(permissions[i]) != 0) {
                requestPermissions.add(permissions[i]);
            }
        }
        if (!requestPermissions.isEmpty()) {
            String[] requestPermissionsArray = new String[requestPermissions.size()];
            for (int i2 = 0; i2 < requestPermissions.size(); i2++) {
                requestPermissionsArray[i2] = requestPermissions.get(i2);
            }
            requestPermissions(requestPermissionsArray, code);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQUEST_PERMISSIONS && grantResults.length > 0 && grantResults[0] == -1) {
            Toast.makeText(this, R.string.srceng_launcher_error_no_permission, 1).show();
            finish();
        }
    }

    public static String getDefaultDir() {
        File dir = Environment.getExternalStorageDirectory();
        return (dir == null || !dir.exists()) ? "/sdcard/" : dir.getPath();
    }

    public static String getAndroidDataDir() {
        String path = getDefaultDir() + "/Android/data/" + PKG_NAME + "/files";
        File directory = new File(path);
        if (!directory.exists()) {
            directory.mkdirs();
        }
        return path;
    }

    public static void changeButtonsStyle(ViewGroup parent) {
        if (sdk < 21) {
            for (int i = parent.getChildCount() - 1; i >= 0; i--) {
                try {
                    View child = parent.getChildAt(i);
                    if (child != null) {
                        if (child instanceof ViewGroup) {
                            changeButtonsStyle((ViewGroup) child);
                        } else if (child instanceof Button) {
                            Button b = (Button) child;
                            Drawable bg = b.getBackground();
                            if (bg != null) {
                                bg.setAlpha(96);
                            }
                            b.setTextColor(-1);
                            b.setTextSize(15.0f);
                            b.setTypeface(b.getTypeface(), 1);
                        } else if (child instanceof EditText) {
                            EditText b2 = (EditText) child;
                            b2.setBackgroundColor(-14211289);
                            b2.setTextColor(-1);
                            b2.setTextSize(15.0f);
                        }
                    }
                } catch (Exception e) {
                }
            }
        }
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        PKG_NAME = getApplication().getPackageName();
        requestWindowFeature(1);
        if (sdk >= 21) {
            super.setTheme(android.R.style.Theme_Material);
        } else {
            super.setTheme(android.R.style.Theme);
        }
        this.mPref = getSharedPreferences("mod", 0);
        setContentView(R.layout.activity_launcher);
        cmdArgs = (EditText) findViewById(R.id.edit_cmdline);
        EnvEdit = (EditText) findViewById(R.id.edit_env);
        GamePath = (EditText) findViewById(R.id.edit_gamepath);
        Button button = (Button) findViewById(R.id.button_launch);
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                LauncherActivity.this.startSource(v);
            }
        });
        Button aboutButton = (Button) findViewById(R.id.button_about);
        aboutButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Dialog dialog = new Dialog(LauncherActivity.this);
                dialog.setTitle(R.string.srceng_launcher_about);
                ScrollView scroll = new ScrollView(LauncherActivity.this);
                scroll.setLayoutParams(new LinearLayout.LayoutParams(-1, -1));
                scroll.setPadding(5, 5, 5, 5);
                TextView text = new TextView(LauncherActivity.this);
                text.setText(R.string.srceng_launcher_about_text);
                text.setLinksClickable(true);
                text.setTextIsSelectable(true);
                Linkify.addLinks(text, 3);
                scroll.addView(text);
                dialog.setContentView(scroll);
                dialog.show();
            }
        });
        Button dirButton = (Button) findViewById(R.id.button_gamedir);
        dirButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent intent = new Intent(LauncherActivity.this, DirchActivity.class);
                intent.addFlags(268435456);
                LauncherActivity.this.startActivity(intent);
            }
        });
        Button steamButton = (Button) findViewById(R.id.button_steam);
        steamButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                LauncherActivity.this.toggleSteamSignIn();
            }
        });
        getResources().getString(R.string.last_commit);
        cmdArgs.setText(this.mPref.getString("argv", "-nobackgroundlevel"));
        GamePath.setText(this.mPref.getString("gamepath", getDefaultDir() + "/srceng"));
        EnvEdit.setText(this.mPref.getString("env", "LIBGL_USEVBO=0"));
        changeButtonsStyle((ViewGroup) getWindow().getDecorView());
        updateSteamAccountUi();
        if (sdk >= 23) {
            applyPermissions(new String[]{"android.permission.WRITE_EXTERNAL_STORAGE", "android.permission.RECORD_AUDIO"}, REQUEST_PERMISSIONS);
        }
    }

    private void toggleSteamSignIn() {
        String steamId = SteamAuthActivity.getLinkedSteamId(this);
        boolean hasCredentials = SteamPresenceManager.hasStoredCredentials(this);

        if (steamId == null || steamId.length() == 0 || !hasCredentials) {
            startActivity(new Intent(this, SteamAuthActivity.class));
            return;
        }

        String linkedName = SteamAuthActivity.getLinkedSteamName(this);
        String accountLabel = (linkedName == null || linkedName.length() == 0) ? steamId : linkedName;
        new AlertDialog.Builder(this)
                .setTitle(R.string.steam_sign_out_title)
                .setMessage(getString(R.string.steam_sign_out_message, accountLabel))
                .setPositiveButton(R.string.steam_sign_out, (dialog, which) -> {
                    getSharedPreferences(SteamAuthActivity.PREFS_NAME, MODE_PRIVATE).edit().clear().apply();
                    SteamPresenceManager.clearStoredCredentials(LauncherActivity.this);
                    updateSteamAccountUi();
                })
                .setNegativeButton(R.string.steam_cancel, null)
                .show();
    }

    private void updateSteamAccountUi() {
        Button steamButton = (Button) findViewById(R.id.button_steam);
        TextView steamStatus = (TextView) findViewById(R.id.steam_account_status);
        if (steamButton == null || steamStatus == null) {
            return;
        }
        String steamId = SteamAuthActivity.getLinkedSteamId(this);
        if (steamId == null || steamId.length() == 0 || !SteamPresenceManager.hasStoredCredentials(this)) {
            steamStatus.setText(steamId == null || steamId.length() == 0
                    ? R.string.steam_not_signed_in
                    : R.string.steam_signed_in_but_presence_not_ready);
            steamButton.setText(R.string.steam_sign_in);
        } else {
            String personaName = SteamAuthActivity.getLinkedSteamName(this);
            String displayName = (personaName == null || personaName.length() == 0)
                    ? steamId : personaName;
            steamStatus.setText(getString(R.string.steam_signed_in_as, displayName));
            steamButton.setText(R.string.steam_sign_out);
            refreshSteamPersonaName(steamId);
        }
    }

    /** Resolve the public persona name without blocking launcher startup. */
    private void refreshSteamPersonaName(final String steamId) {
        if (steamNameLookupInProgress) {
            return;
        }
        final SharedPreferences preferences = getSharedPreferences(
                SteamAuthActivity.PREFS_NAME, MODE_PRIVATE);
        String cachedNameForId = preferences.getString(
                SteamAuthActivity.PREF_STEAM_NAME_FOR_ID, null);
        String cachedName = preferences.getString(SteamAuthActivity.PREF_STEAM_NAME, null);
        if (steamId.equals(cachedNameForId) && cachedName != null && cachedName.trim().length() > 0) {
            return;
        }
        long lastAttempt = preferences.getLong(
                SteamAuthActivity.PREF_STEAM_NAME_LAST_ATTEMPT, 0L);
        long now = System.currentTimeMillis();
        if (lastAttempt > 0L && now - lastAttempt < STEAM_PROFILE_RETRY_MS) {
            return;
        }

        steamNameLookupInProgress = true;
        preferences.edit().putLong(
                SteamAuthActivity.PREF_STEAM_NAME_LAST_ATTEMPT, now).apply();
        STEAM_PROFILE_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                final String personaName = SteamAuthActivity.fetchPersonaName(steamId);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        steamNameLookupInProgress = false;
                        String currentSteamId = SteamAuthActivity.getLinkedSteamId(LauncherActivity.this);
                        if (personaName != null && personaName.trim().length() > 0
                                && steamId.equals(currentSteamId)) {
                            preferences.edit()
                                    .putString(SteamAuthActivity.PREF_STEAM_NAME, personaName)
                                    .putString(SteamAuthActivity.PREF_STEAM_NAME_FOR_ID, steamId)
                                    .apply();
                            updateSteamAccountUi();
                        }
                    }
                });
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateSteamAccountUi();
    }

    public void saveSettings(SharedPreferences.Editor editor) {
        String argv = cmdArgs.getText().toString();
        String gamepath = GamePath.getText().toString();
        String env = EnvEdit.getText().toString();
        editor.putString("argv", argv);
        editor.putString("gamepath", gamepath);
        editor.putString("env", env);
        editor.commit();
    }

    public void startSource(View view) {
        GamePath.getText().toString();
        SharedPreferences.Editor editor = this.mPref.edit();
        saveSettings(editor);
        if (sdk >= 19) {
            editor.putBoolean("immersive_mode", true);
        } else {
            editor.putBoolean("immersive_mode", false);
        }
        editor.commit();
        Intent intent = new Intent(this, SDLActivity.class);
        intent.addFlags(268435456);
        startActivity(intent);
    }

    @Override
    public void onPause() {
        Log.v("SRCAPK", "onPause");
        saveSettings(this.mPref.edit());
        super.onPause();
    }
}
