package me.nillerusr;

import android.content.Context;
import android.util.Log;

import in.dragonbra.javasteam.base.ClientMsgProtobuf;
import in.dragonbra.javasteam.enums.EMsg;
import in.dragonbra.javasteam.enums.EPersonaState;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.enums.EOSType;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesClientserver.CMsgClientGamesPlayed;
import in.dragonbra.javasteam.steam.authentication.AuthPollResult;
import in.dragonbra.javasteam.steam.authentication.AuthSessionDetails;
import in.dragonbra.javasteam.steam.authentication.CredentialsAuthSession;
import in.dragonbra.javasteam.steam.authentication.AuthenticationException;
import in.dragonbra.javasteam.steam.authentication.IAuthenticator;
import in.dragonbra.javasteam.steam.authentication.SteamAuthentication;
import in.dragonbra.javasteam.steam.handlers.steamfriends.SteamFriends;
import in.dragonbra.javasteam.steam.handlers.steammasterserver.SteamMasterServer;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.handlers.steamauthticket.SteamAuthTicket;
import in.dragonbra.javasteam.steam.handlers.steamauthticket.TicketInfo;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.configuration.SteamConfiguration;
import in.dragonbra.javasteam.util.log.LogListener;
import in.dragonbra.javasteam.util.log.LogManager;
import in.dragonbra.javasteam.networking.steam3.ProtocolTypes;
import in.dragonbra.javasteam.types.GameID;

import java.util.EnumSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.security.Security;

import org.bouncycastle.jce.provider.BouncyCastleProvider;

/** Owns one Steam client connection for credential setup or in-game presence. */
public final class SteamPresenceSession {
    private static final String TAG = "SteamPresence";
    private static final int TF2_APP_ID = 440;

    private final Context appContext;
    private final String expectedSteamId;
    private final String savedUsername;
    private final String savedRefreshToken;
    private volatile String credentialPassword;
    private final boolean setupMode;
    private final SteamPresenceManager.Listener listener;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final ScheduledExecutorService reconnectExecutor = Executors.newSingleThreadScheduledExecutor();

    private volatile boolean stopRequested;
    private volatile boolean loggedOn;
    private volatile boolean logonPending;
    private volatile boolean publishedGame;
    private volatile SteamClient steamClient;
    private volatile SteamUser steamUser;
    private volatile SteamFriends steamFriends;
    private volatile SteamServerBridge serverBridge;
    private volatile String pendingUsername;
    private volatile String pendingRefreshToken;
    private volatile CompletableFuture<AuthPollResult> authPollFuture;
    private volatile CompletableFuture<String> pendingGuardFuture;
    private volatile boolean reconnectingForSetup;
    private volatile int failedConnects;

    private final LogListener javaSteamLogger = new LogListener() {
        @Override
        public void onLog(Class<?> clazz, String message, Throwable throwable) {
            Log.i(TAG, "JavaSteam [" + (clazz == null ? "?" : clazz.getSimpleName()) + "]: "
                    + (message == null ? "" : message), throwable);
        }

        @Override
        public void onError(Class<?> clazz, String message, Throwable throwable) {
            Log.e(TAG, "JavaSteam [" + (clazz == null ? "?" : clazz.getSimpleName()) + "]: "
                    + (message == null ? "" : message), throwable);
        }
    };

    public SteamPresenceSession(Context context, String accountId, String username,
                                String refreshToken, String password, boolean setup,
                                SteamPresenceManager.Listener callback) {
        appContext = context.getApplicationContext();
        expectedSteamId = accountId;
        savedUsername = username;
        savedRefreshToken = refreshToken;
        credentialPassword = password;
        setupMode = setup;
        listener = callback;
    }

    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        Thread thread = new Thread(this::runClientLoop, "SteamPresenceClient");
        thread.setDaemon(true);
        thread.start();
    }

    private void runClientLoop() {
        try {
            installBouncyCastleProvider();
            SteamConfiguration configuration = SteamConfiguration.create(builder -> {
                builder.withProtocolTypes(EnumSet.of(ProtocolTypes.WEB_SOCKET));
                builder.withDirectoryFetch(true);
            });
            steamClient = new SteamClient(configuration);
            try {
                LogManager.addListener(javaSteamLogger);
            } catch (Exception e) {
                Log.w(TAG, "Could not attach JavaSteam diagnostic logger", e);
            }
            CallbackManager callbacks = new CallbackManager(steamClient);
            steamUser = steamClient.getHandler(SteamUser.class);
            if (steamUser == null) {
                throw new IllegalStateException("JavaSteam did not provide its SteamUser handler.");
            }
            steamFriends = steamClient.getHandler(SteamFriends.class);
            if (steamFriends == null) {
                throw new IllegalStateException("JavaSteam did not provide its SteamFriends handler.");
            }

            callbacks.subscribe(ConnectedCallback.class, this::onConnected);
            callbacks.subscribe(DisconnectedCallback.class, this::onDisconnected);
            callbacks.subscribe(LoggedOnCallback.class, this::onLoggedOn);

            if (stopRequested) {
                return;
            }
            Log.i(TAG, setupMode
                    ? "Connecting to Steam for credential authentication (WebSocket, directory fetch enabled)"
                    : "Connecting to Steam for game presence (WebSocket, directory fetch enabled)");
            steamClient.connect();
            while (!stopRequested) {
                callbacks.runWaitCallbacks(1000L);
            }
        } catch (Exception e) {
            Log.e(TAG, "Steam client loop failed", e);
            failSetup("Steam connection failed: " + rootMessage(e));
        } finally {
            reconnectExecutor.shutdownNow();
            CompletableFuture<AuthPollResult> future = authPollFuture;
            if (future != null && !future.isDone()) {
                future.cancel(true);
            }
            CompletableFuture<String> guardFuture = pendingGuardFuture;
            if (guardFuture != null && !guardFuture.isDone()) {
                guardFuture.cancel(true);
            }
            Log.i(TAG, "Steam presence client stopped");
            try {
                LogManager.removeListener(javaSteamLogger);
            } catch (Exception ignored) {
            }
            credentialPassword = null;
            SteamPresenceManager.sessionFinished(this);
        }
    }

    private void onConnected(ConnectedCallback ignored) {
        Log.i(TAG, "Connected to Steam CM");
        if (stopRequested || logonPending || loggedOn) {
            return;
        }
        if (setupMode) {
            reconnectingForSetup = false;
            beginCredentialAuthentication();
        } else {
            logonWithSavedCredentials();
        }
    }

    private void beginCredentialAuthentication() {
        if (savedUsername == null || credentialPassword == null || credentialPassword.length() == 0) {
            failSetup("Steam username or password is missing.");
            return;
        }
        notifyStatus("Connected to Steam. Authenticating with your Steam credentials…");

        try {
            AuthSessionDetails authDetails = new AuthSessionDetails();
            authDetails.username = savedUsername;
            authDetails.password = credentialPassword;
            authDetails.deviceFriendlyName = "Android Team Fortress 2";
            authDetails.persistentSession = true;
            authDetails.clientOSType = EOSType.AndroidUnknown;
            authDetails.authenticator = createAuthenticator();

            Log.i(TAG, "Starting JavaSteam credential authentication request");
            CompletableFuture<CredentialsAuthSession> authStart = new SteamAuthentication(steamClient)
                    .beginAuthSessionViaCredentials(authDetails);
            authStart.whenComplete((authSession, beginError) -> {
                if (stopRequested) {
                    return;
                }
                if (beginError != null || authSession == null) {
                    credentialPassword = null;
                    authDetails.password = null;
                    Throwable cause = unwrapCompletionError(beginError);
                    Log.e(TAG, "JavaSteam credential authentication request completed with an error", cause);
                    if (cause instanceof AuthenticationException) {
                        failSetup("Steam credential authentication was rejected: " + rootMessage(cause));
                    } else {
                        Log.w(TAG, "Steam credential authentication start was interrupted; reconnecting", cause);
                        scheduleCredentialReconnect();
                    }
                    return;
                }

                try {
                    Log.i(TAG, "JavaSteam credential authentication session created; waiting for Steam Guard/auth completion");
                    authPollFuture = authSession.pollingWaitForResult();
                    authPollFuture.whenComplete((authResult, pollError) -> {
                        credentialPassword = null;
                        authDetails.password = null;
                        if (stopRequested) {
                            return;
                        }
                        if (pollError != null) {
                            Throwable cause = unwrapCompletionError(pollError);
                            Log.e(TAG, "JavaSteam credential authentication polling completed with an error", cause);
                            if (cause instanceof AuthenticationException) {
                                failSetup("Steam credential authentication failed: " + rootMessage(cause));
                            } else {
                                Log.w(TAG, "Steam credential polling ended while the CM connection was unstable", cause);
                                scheduleCredentialReconnect();
                            }
                            return;
                        }
                        if (authResult == null || authResult.getRefreshToken() == null
                                || authResult.getRefreshToken().length() == 0) {
                            failSetup("Steam did not return a reusable client refresh token.");
                            return;
                        }
                        pendingUsername = authResult.getAccountName();
                        if (pendingUsername == null || pendingUsername.length() == 0) {
                            pendingUsername = savedUsername;
                        }
                        pendingRefreshToken = authResult.getRefreshToken();
                        Log.i(TAG, "Steam credential authentication completed; verifying client login");
                        LogOnDetails details = new LogOnDetails();
                        details.setUsername(pendingUsername);
                        details.setAccessToken(pendingRefreshToken);
                        details.setLoginID(SteamPresenceManager.getLoginId(appContext));
                        details.setShouldRememberPassword(true);
                        logonPending = true;
                        steamUser.logOn(details);
                    });
                } catch (AuthenticationException e) {
                    credentialPassword = null;
                    authDetails.password = null;
                    failSetup("Steam credential authentication failed: " + rootMessage(e));
                }
            });
        } catch (Exception e) {
            credentialPassword = null;
            failSetup("Could not start Steam credential authentication: " + rootMessage(e));
        }
    }

    private static void installBouncyCastleProvider() {
        try {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
            Security.addProvider(new BouncyCastleProvider());
            Log.i(TAG, "Bouncy Castle provider installed for JavaSteam authentication");
        } catch (Throwable t) {
            Log.w(TAG, "Could not install Bouncy Castle provider; Android crypto will be used", t);
        }
    }

    private IAuthenticator createAuthenticator() {
        return new IAuthenticator() {
            @Override
            public CompletableFuture<String> getDeviceCode(boolean previousCodeWasIncorrect) {
                return requestGuardCode(true,
                        "Enter the Steam Guard code from your authenticator app.",
                        previousCodeWasIncorrect);
            }

            @Override
            public CompletableFuture<String> getEmailCode(String emailMessage,
                                                           boolean previousCodeWasIncorrect) {
                return requestGuardCode(false,
                        emailMessage == null || emailMessage.trim().length() == 0
                                ? "Steam sent a Steam Guard code to your email."
                                : emailMessage,
                        previousCodeWasIncorrect);
            }

            @Override
            public CompletableFuture<Boolean> acceptDeviceConfirmation() {
                notifyDeviceConfirmationRequired();
                return CompletableFuture.completedFuture(true);
            }
        };
    }

    private CompletableFuture<String> requestGuardCode(boolean deviceCode, String message,
                                                        boolean previousCodeWasIncorrect) {
        CompletableFuture<String> future = new CompletableFuture<>();
        pendingGuardFuture = future;
        if (deviceCode) {
            notifyStatus(previousCodeWasIncorrect
                    ? "The previous Steam Guard code was rejected. Enter a new code."
                    : "Steam Guard code required.");
        } else {
            notifyStatus(previousCodeWasIncorrect
                    ? "The previous email Steam Guard code was rejected. Enter a new code."
                    : "Email Steam Guard code required.");
        }
        notifyGuardCodeRequired(deviceCode, message, previousCodeWasIncorrect);
        return future;
    }

    /** Called by the Activity through SteamPresenceManager. */
    public void submitGuardCode(String code) {
        CompletableFuture<String> future = pendingGuardFuture;
        if (future != null && !future.isDone()) {
            future.complete(code);
        }
    }

    private void logonWithSavedCredentials() {
        if (savedUsername == null || savedRefreshToken == null || savedRefreshToken.length() == 0) {
            stopRequested = true;
            return;
        }
        LogOnDetails details = new LogOnDetails();
        details.setUsername(savedUsername);
        details.setAccessToken(savedRefreshToken);
        details.setLoginID(SteamPresenceManager.getLoginId(appContext));
        details.setShouldRememberPassword(true);
        logonPending = true;
        Log.i(TAG, "Logging into Steam CM with saved client refresh token");
        steamUser.logOn(details);
    }

    private void onLoggedOn(LoggedOnCallback callback) {
        logonPending = false;
        Log.i(TAG, "LoggedOnCallback result=" + callback.getResult()
                + ", steamId=" + String.valueOf(steamClient == null || steamClient.getSteamID() == null
                ? null : Long.toUnsignedString(steamClient.getSteamID().convertToUInt64())));
        if (callback.getResult() != EResult.OK) {
            String failure = "Steam login rejected: " + callback.getResult();
            Log.e(TAG, failure + (callback.getExtendedResult() == null
                    ? "" : " (" + callback.getExtendedResult() + ")"));
            if (setupMode) {
                failSetup(failure);
            } else if (callback.getResult() == EResult.InvalidPassword
                    || callback.getResult() == EResult.AccessDenied
                    || callback.getResult() == EResult.Expired
                    || callback.getResult() == EResult.Revoked) {
                stopRequested = true;
                disconnectQuietly();
                SteamPresenceManager.clearStoredCredentials(appContext);
            } else {
                disconnectQuietly();
            }
            return;
        }

        failedConnects = 0;
        String actualSteamId = null;
        try {
            if (steamClient.getSteamID() != null) {
                actualSteamId = Long.toUnsignedString(steamClient.getSteamID().convertToUInt64());
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not read the authenticated SteamID", e);
        }

        if (actualSteamId == null || actualSteamId.length() == 0) {
            failSetup("Steam signed in, but no SteamID was returned.");
            return;
        }

        if (expectedSteamId != null && !expectedSteamId.equals(actualSteamId)) {
            String message = "The Steam credentials belong to a different account than the account linked in the launcher.";
            Log.e(TAG, message + " (expected=" + expectedSteamId + ", actual=" + actualSteamId + ")");
            if (setupMode) {
                failSetup(message);
            } else {
                stopRequested = true;
                disconnectQuietly();
                SteamPresenceManager.clearStoredCredentials(appContext);
            }
            return;
        }

        loggedOn = true;

        try {
            steamFriends.setPersonaState(EPersonaState.Online);
            Log.i(TAG, "Steam persona set to Online");
        } catch (Exception e) {
            Log.w(TAG, "Could not set Steam persona state to Online", e);
        }

        if (setupMode) {
            try {
                if (pendingRefreshToken == null || pendingRefreshToken.length() == 0) {
                    failSetup("Steam did not return a reusable client refresh token.");
                    return;
                }
                SteamPresenceManager.saveCredentials(appContext, actualSteamId,
                        pendingUsername == null || pendingUsername.length() == 0
                                ? savedUsername : pendingUsername,
                        pendingRefreshToken);
                SteamAuthActivity.setLinkedSteamAccount(appContext, actualSteamId);
                Log.i(TAG, "Steam client credentials saved securely for account " + actualSteamId);
                notifyStatus("Steam sign-in complete. Currently Playing is now enabled automatically.");
                notifyReady(actualSteamId);
                credentialPassword = null;
                stopRequested = true;
                disconnectQuietly();
            } catch (Exception e) {
                failSetup("Steam signed in, but the client token could not be saved securely: " + rootMessage(e));
            }
            return;
        }

        publishCurrentlyPlaying();
        startServerBridge();
        generateTf2SteamAuthTicket();
    }

    private void generateTf2SteamAuthTicket() {
            if (setupMode || stopRequested || steamClient == null || !loggedOn) {
                return;
            }

            try {
                SteamAuthTicket authTicket = steamClient.getHandler(SteamAuthTicket.class);
                if (authTicket == null) {
                    Log.e(TAG, "SteamAuthTicket handler is unavailable; cannot generate TF2 auth ticket");
                    return;
                }

                Log.i(TAG, "Requesting Steam auth-session ticket for TF2 AppID " + TF2_APP_ID);

                authTicket.getAuthSessionTicket(TF2_APP_ID).whenComplete((ticketInfo, error) -> {
                    if (error != null) {
                        Log.e(TAG, "TF2 Steam auth-session ticket generation failed",
                                unwrapCompletionError(error));
                        return;
                    }

                    if (ticketInfo == null || ticketInfo.getTicket() == null
                            || ticketInfo.getTicket().length == 0) {
                        Log.e(TAG, "TF2 Steam auth-session ticket generation returned an empty ticket");
                        return;
                    }

                    try {
                        if (steamClient.getSteamID() == null) {
                            Log.e(TAG, "TF2 auth ticket generated, but JavaSteam has no SteamID");
                            return;
                        }

                        long steamId64 = steamClient.getSteamID().convertToUInt64();
                        byte[] ticket = ticketInfo.getTicket();

                        Log.i(TAG, "Generated TF2 Steam auth-session ticket: bytes="
                                + ticket.length
                                + " SteamID=" + Long.toUnsignedString(steamId64));

                        com.valvesoftware.ValveActivity2.setSteamAuthSessionTicket(
                                ticket, steamId64);
                    } catch (Exception e) {
                        Log.e(TAG, "Could not pass TF2 Steam auth-session ticket to native code", e);
                    }
                });
            } catch (Exception e) {
                Log.e(TAG, "Could not request TF2 Steam auth-session ticket", e);
            }
        }

    private synchronized void startServerBridge() {
        SteamMasterServer master = steamClient.getHandler(SteamMasterServer.class);
        if (master == null || stopRequested) {
            return;
        }
        if (serverBridge == null) {
            serverBridge = new SteamServerBridge(master);
        }
        serverBridge.start();
    }

    private void publishCurrentlyPlaying() {
        try {
            ClientMsgProtobuf<CMsgClientGamesPlayed.Builder> request =
                    new ClientMsgProtobuf<>(CMsgClientGamesPlayed.class, EMsg.ClientGamesPlayed);
            CMsgClientGamesPlayed.GamePlayed game = CMsgClientGamesPlayed.GamePlayed.newBuilder()
                    .setGameId(new GameID(TF2_APP_ID).convertToUInt64())
                    .setGameExtraInfo("Team Fortress 2")
                    .build();
            request.getBody().addGamesPlayed(game);
            Log.i(TAG, "Sending ClientGamesPlayed: AppID=440, connected="
                    + steamClient.isConnected() + ", loggedOn=" + loggedOn);
            steamClient.send(request);
            publishedGame = true;
            Log.i(TAG, "Published Steam playing status for Team Fortress 2 (AppID 440)");
        } catch (Exception e) {
            Log.e(TAG, "Could not publish Team Fortress 2 playing status", e);
        }
    }

    private void onDisconnected(DisconnectedCallback callback) {
        loggedOn = false;
        logonPending = false;
        Log.w(TAG, "Disconnected from Steam (userInitiated=" + callback.isUserInitiated() + ")");
        if (stopRequested) {
            return;
        }

        if (setupMode) {
            if (++failedConnects >= 5) {
                failSetup("Could not reach Steam. Check your internet connection and try again.");
                return;
            }
            reconnectingForSetup = true;
            CompletableFuture<AuthPollResult> future = authPollFuture;
            authPollFuture = null;
            if (future != null && !future.isDone()) {
                future.cancel(true);
            }
            CompletableFuture<String> guardFuture = pendingGuardFuture;
            pendingGuardFuture = null;
            if (guardFuture != null && !guardFuture.isDone()) {
                guardFuture.cancel(true);
            }
            notifyStatus("Steam connection interrupted; reconnecting…");
            scheduleReconnect(3L);
            return;
        }

        Log.w(TAG, "Steam disconnected; retrying the client connection");
        scheduleReconnect(Math.min(5L << Math.min(failedConnects++, 4), 60L));
    }

    private void scheduleCredentialReconnect() {
        if (stopRequested || reconnectExecutor.isShutdown()) {
            return;
        }
        reconnectingForSetup = true;
        CompletableFuture<AuthPollResult> future = authPollFuture;
        authPollFuture = null;
        if (future != null && !future.isDone()) {
            future.cancel(true);
        }
        scheduleReconnect(3L);
    }

    private void scheduleReconnect(long delaySeconds) {
        if (stopRequested || reconnectExecutor.isShutdown()) {
            return;
        }
        reconnectExecutor.schedule(() -> {
            if (stopRequested || steamClient == null) {
                return;
            }
            try {
                Log.i(TAG, "Attempting to reconnect to Steam");
                steamClient.connect();
            } catch (Exception e) {
                Log.w(TAG, "Steam reconnect attempt failed", e);
                scheduleReconnect(Math.min(delaySeconds * 2L, 60L));
            }
        }, delaySeconds, TimeUnit.SECONDS);
    }

    public void stop() {
        if (stopRequested) {
            return;
        }
        stopRequested = true;
        synchronized (this) {
            if (serverBridge != null) {
                serverBridge.stop();
            }
        }
        CompletableFuture<AuthPollResult> future = authPollFuture;
        if (future != null) {
            future.cancel(true);
        }
        CompletableFuture<String> guardFuture = pendingGuardFuture;
        if (guardFuture != null) {
            guardFuture.cancel(true);
        }

        SteamClient client = steamClient;
        if (client != null) {
            if (publishedGame && client.isConnected()) {
                try {
                    ClientMsgProtobuf<CMsgClientGamesPlayed.Builder> clear =
                            new ClientMsgProtobuf<>(CMsgClientGamesPlayed.class, EMsg.ClientGamesPlayed);
                    client.send(clear);
                } catch (Exception e) {
                    Log.w(TAG, "Could not clear the Steam playing status before disconnect", e);
                }
            }
            disconnectQuietly();
        }
        reconnectExecutor.shutdownNow();
    }

    private void disconnectQuietly() {
        SteamClient client = steamClient;
        if (client != null) {
            try {
                client.disconnect();
            } catch (Exception e) {
                Log.w(TAG, "Steam disconnect failed", e);
            }
        }
    }

    private void failSetup(String message) {
        if (stopRequested) {
            return;
        }
        Log.e(TAG, message);
        notifyError(message);
        credentialPassword = null;
        stopRequested = true;
        disconnectQuietly();
    }

    private void notifyStatus(String message) {
        if (listener != null) {
            listener.onStatus(message);
        }
    }

    private void notifyReady(String steamId) {
        if (listener != null) {
            listener.onReady(steamId);
        }
    }

    private void notifyError(String message) {
        if (listener != null) {
            listener.onError(message);
        }
    }

    private void notifyGuardCodeRequired(boolean deviceCode, String message,
                                         boolean previousCodeWasIncorrect) {
        if (listener != null) {
            listener.onGuardCodeRequired(deviceCode, message, previousCodeWasIncorrect);
        }
    }

    private void notifyDeviceConfirmationRequired() {
        if (listener != null) {
            listener.onDeviceConfirmationRequired();
        }
    }

    private static Throwable unwrapCompletionError(Throwable error) {
        Throwable current = error;
        while (current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException) {
            if (current.getCause() == null) {
                break;
            }
            current = current.getCause();
        }
        return current;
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

}
