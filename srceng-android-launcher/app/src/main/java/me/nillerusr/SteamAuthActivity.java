package me.nillerusr;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.valvesoftware.source.tf2.R;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import org.xmlpull.v1.XmlPullParser;

/**
 * Steam credential login. The password is used only for the authentication
 * request; the launcher stores the resulting Steam client refresh token,
 * encrypted with Android Keystore, instead of storing the password.
 */
public final class SteamAuthActivity extends Activity {
    public static final String PREFS_NAME = "steam_auth";
    public static final String PREF_STEAM_ID = "steam_id";
    public static final String PREF_STEAM_NAME = "steam_persona_name";
    public static final String PREF_STEAM_NAME_FOR_ID = "steam_persona_name_for_id";
    public static final String PREF_STEAM_NAME_LAST_ATTEMPT = "steam_persona_name_last_attempt";

    private EditText usernameView;
    private EditText passwordView;
    private TextView statusView;
    private Button signInButton;
    private boolean ready;
    private boolean authenticating;

    /** Returns the Steam account linked to this launcher installation. */
    public static String getLinkedSteamId(Context context) {
        return context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getString(PREF_STEAM_ID, null);
    }

    /** Returns the cached public Steam persona name for the currently linked ID. */
    public static String getLinkedSteamName(Context context) {
        SharedPreferences preferences = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String steamId = preferences.getString(PREF_STEAM_ID, null);
        String nameForId = preferences.getString(PREF_STEAM_NAME_FOR_ID, null);
        String personaName = preferences.getString(PREF_STEAM_NAME, null);
        if (steamId == null || !steamId.equals(nameForId)
                || personaName == null || personaName.trim().length() == 0) {
            return null;
        }
        return personaName;
    }

    /** Stores only non-secret account identity information after authentication succeeds. */
    static void setLinkedSteamAccount(Context context, String steamId) {
        SharedPreferences preferences = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        preferences.edit()
                .putString(PREF_STEAM_ID, steamId)
                .remove(PREF_STEAM_NAME)
                .remove(PREF_STEAM_NAME_FOR_ID)
                .putLong("signed_in_at", System.currentTimeMillis())
                .apply();
    }

    /**
     * Fetches the public persona name from Steam Community's profile XML.
     * This endpoint is only used for display; a failure never affects sign-in.
     */
    public static String fetchPersonaName(String steamId) {
        if (steamId == null || !steamId.matches("[0-9]{17}")) {
            return null;
        }

        HttpURLConnection connection = null;
        try {
            URL profileUrl = new URL("https://steamcommunity.com/profiles/" + steamId + "/?xml=1");
            connection = (HttpURLConnection) profileUrl.openConnection();
            connection.setRequestMethod("GET");
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(7000);
            connection.setReadTimeout(7000);
            connection.setRequestProperty("Accept", "application/xml, text/xml;q=0.9");
            connection.setRequestProperty("User-Agent", "SourceEngineAndroidLauncher/1.0");

            int responseCode = connection.getResponseCode();
            if (responseCode != HttpURLConnection.HTTP_OK) {
                return null;
            }

            InputStream input = connection.getInputStream();
            try {
                XmlPullParser parser = android.util.Xml.newPullParser();
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
                parser.setInput(new InputStreamReader(input, "UTF-8"));
                int event = parser.getEventType();
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && "steamID".equals(parser.getName())) {
                        String value = parser.nextText();
                        if (value != null) {
                            value = value.trim();
                            if (value.length() > 0 && value.length() <= 128) {
                                return value;
                            }
                        }
                        return null;
                    }
                    event = parser.next();
                }
            } finally {
                input.close();
            }
        } catch (Exception ignored) {
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
        return null;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildContentView();
    }

    private void buildContentView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(18));
        root.setBackgroundColor(Color.rgb(37, 37, 37));
        root.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView title = new TextView(this);
        title.setText(R.string.steam_auth_title);
        title.setTextColor(Color.WHITE);
        title.setTextSize(22.0f);
        title.setGravity(Gravity.CENTER);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        root.addView(title, matchWrap());

        TextView instructions = new TextView(this);
        instructions.setText(R.string.steam_auth_instructions);
        instructions.setTextColor(Color.WHITE);
        instructions.setTextSize(14.0f);
        instructions.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams instructionsParams = matchWrap();
        instructionsParams.topMargin = dp(12);
        root.addView(instructions, instructionsParams);

        usernameView = new EditText(this);
        usernameView.setSingleLine(true);
        usernameView.setHint(R.string.steam_username);
        usernameView.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL);
        usernameView.setTextColor(Color.WHITE);
        usernameView.setHintTextColor(Color.LTGRAY);
        LinearLayout.LayoutParams userParams = matchWrap();
        userParams.topMargin = dp(18);
        root.addView(usernameView, userParams);

        passwordView = new EditText(this);
        passwordView.setSingleLine(true);
        passwordView.setHint(R.string.steam_password);
        passwordView.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        passwordView.setTextColor(Color.WHITE);
        passwordView.setHintTextColor(Color.LTGRAY);
        LinearLayout.LayoutParams passwordParams = matchWrap();
        passwordParams.topMargin = dp(10);
        root.addView(passwordView, passwordParams);

        statusView = new TextView(this);
        statusView.setText(R.string.steam_auth_loading);
        statusView.setTextColor(Color.rgb(247, 154, 16));
        statusView.setTextSize(13.0f);
        statusView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams statusParams = matchWrap();
        statusParams.topMargin = dp(14);
        root.addView(statusView, statusParams);

        signInButton = new Button(this);
        signInButton.setText(R.string.steam_sign_in_action);
        signInButton.setOnClickListener(v -> beginLogin());
        LinearLayout.LayoutParams buttonParams = matchWrap();
        buttonParams.topMargin = dp(18);
        root.addView(signInButton, buttonParams);

        Button cancelButton = new Button(this);
        cancelButton.setText(R.string.steam_cancel);
        cancelButton.setOnClickListener(v -> {
            SteamPresenceManager.cancelSetup();
            finish();
        });
        LinearLayout.LayoutParams cancelParams = matchWrap();
        cancelParams.topMargin = dp(8);
        root.addView(cancelButton, cancelParams);

        setContentView(root);
        statusView.setText(R.string.steam_auth_ready);
    }

    private void beginLogin() {
        if (authenticating) {
            return;
        }
        String username = usernameView.getText().toString().trim();
        String password = passwordView.getText().toString();
        if (username.length() == 0) {
            usernameView.setError(getString(R.string.steam_username_required));
            usernameView.requestFocus();
            return;
        }
        if (password.length() == 0) {
            passwordView.setError(getString(R.string.steam_password_required));
            passwordView.requestFocus();
            return;
        }

        authenticating = true;
        signInButton.setEnabled(false);
        usernameView.setEnabled(false);
        passwordView.setEnabled(false);
        statusView.setText(R.string.steam_auth_connecting);

        SteamPresenceManager.startCredentialSetup(this, username, password,
                new SteamPresenceManager.Listener() {
                    @Override
                    public void onStatus(final String message) {
                        runOnUiThread(() -> {
                            if (!isFinishing() && !isDestroyed()) {
                                statusView.setText(message);
                            }
                        });
                    }

                    @Override
                    public void onGuardCodeRequired(final boolean deviceCode,
                                                    final String message,
                                                    final boolean previousCodeWasIncorrect) {
                        runOnUiThread(() -> showGuardCodeDialog(deviceCode, message, previousCodeWasIncorrect));
                    }

                    @Override
                    public void onDeviceConfirmationRequired() {
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            new AlertDialog.Builder(SteamAuthActivity.this)
                                    .setTitle(R.string.steam_guard_confirmation_title)
                                    .setMessage(R.string.steam_guard_confirmation_message)
                                    .setPositiveButton(R.string.steam_guard_confirmation_wait, null)
                                    .setNegativeButton(R.string.steam_cancel, null)
                                    .show();
                        });
                    }

                    @Override
                    public void onReady(String steamId) {
                        runOnUiThread(() -> {
                            ready = true;
                            authenticating = false;
                            statusView.setText(R.string.steam_auth_success);
                            passwordView.setText("");
                            Toast.makeText(SteamAuthActivity.this,
                                    R.string.steam_auth_success, Toast.LENGTH_SHORT).show();
                            finish();
                        });
                    }

                    @Override
                    public void onError(final String message) {
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            authenticating = false;
                            signInButton.setEnabled(true);
                            usernameView.setEnabled(true);
                            passwordView.setEnabled(true);
                            passwordView.setText("");
                            statusView.setText(message);
                        });
                    }
                });
        passwordView.setText("");
    }

    private void showGuardCodeDialog(boolean deviceCode, String message, boolean previousCodeWasIncorrect) {
        if (isFinishing() || isDestroyed()) return;
        EditText codeView = new EditText(this);
        codeView.setSingleLine(true);
        codeView.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL);
        codeView.setHint(deviceCode ? R.string.steam_guard_code_hint : R.string.steam_guard_email_hint);

        String prompt = message == null || message.trim().length() == 0
                ? getString(deviceCode ? R.string.steam_guard_code_required : R.string.steam_guard_email_required)
                : message;
        if (previousCodeWasIncorrect) {
            prompt += "\n\n" + getString(R.string.steam_guard_previous_code_incorrect);
        }

        LinearLayout container = new LinearLayout(this);
        container.setPadding(dp(20), 0, dp(20), 0);
        container.addView(codeView, matchWrap());

        new AlertDialog.Builder(this)
                .setTitle(deviceCode ? R.string.steam_guard_code_title : R.string.steam_guard_email_title)
                .setMessage(prompt)
                .setView(container)
                .setPositiveButton(R.string.steam_guard_submit, (dialog, which) -> {
                    String code = codeView.getText().toString().trim();
                    if (code.length() == 0) {
                        statusView.setText(R.string.steam_guard_code_required);
                        return;
                    }
                    statusView.setText(R.string.steam_auth_verifying);
                    SteamPresenceManager.submitGuardCode(code);
                })
                .setNegativeButton(R.string.steam_cancel, (dialog, which) -> {
                    SteamPresenceManager.cancelSetup();
                    finish();
                })
                .show();
        codeView.requestFocus();
    }

    @Override
    public void onBackPressed() {
        if (authenticating && !ready) {
            SteamPresenceManager.cancelSetup();
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (!ready) {
            SteamPresenceManager.cancelSetup();
        }
        super.onDestroy();
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
