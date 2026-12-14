/*
 * Copyright (c) 2026 Mica Technologies
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License,
 * or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty
 * of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.micatechnologies.minecraft.launcher.utilities;

import com.micatechnologies.minecraft.launcher.LauncherCore;
import com.micatechnologies.minecraft.launcher.config.ConfigManager;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.game.modpack.GameModPack;
import com.micatechnologies.minecraft.launcher.game.modpack.GameModPackManager;
import com.micatechnologies.minecraft.launcher.gui.GUIUtilities;
import com.micatechnologies.minecraft.launcher.gui.MCLauncherAbstractGui;
import com.micatechnologies.minecraft.launcher.gui.MCLauncherGuiController;
import com.micatechnologies.minecraft.launcher.gui.MCLauncherMainGui;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Parses and dispatches {@code mmcl://} URIs that deep-link into the launcher. The website
 * (and any future tooling that wants to hand a user off to the desktop launcher) emits URIs
 * shaped like:
 *
 * <pre>
 *   mmcl://add?url=&lt;url-encoded modpack manifest URL&gt;     — install/register a modpack
 *   mmcl://play?name=&lt;pack name or friendly name&gt;          — launch a specific installed pack
 *   mmcl://join?url=&lt;url-encoded modpack manifest URL&gt;    — install (if needed) AND launch a modpack
 *   mmcl://open                                                  — just bring the launcher to focus
 * </pre>
 *
 * <p>{@code mmcl://join} is the action Discord's "Join Game" button hands back through
 * {@link DiscordRpcUtility}'s onActivityJoin callback when a friend clicks to join a session.
 * It combines add + play so the friend doesn't have to install the pack manually first.</p>
 *
 * <p>Two delivery paths into this handler:</p>
 * <ol>
 *     <li><b>Cold start.</b> The OS hands the URI to the launcher via argv. {@code LauncherCore.parseLauncherArgs}
 *         detects the {@code mmcl://} prefix and stashes it in
 *         {@link LauncherCore#consumePendingLauncherUri()} for the launcher session to
 *         dispatch once the main GUI is up.</li>
 *     <li><b>Already running.</b> macOS routes URIs through
 *         {@code Desktop.setOpenURIHandler}, registered alongside the other system-app
 *         handlers in {@code SystemMenuBarManager}. On Windows and Linux the OS launches a
 *         fresh process per URI; that process fails to acquire the single-instance lock and
 *         forwards the URI to the running launcher over the {@code SingleInstanceLock} IPC
 *         channel, which dispatches it here. (The token both processes authenticate with is
 *         anchored to the game-mode-independent client config path so the two — with
 *         different working directories — agree on its location.)</li>
 * </ol>
 *
 * <p>In both delivery paths, the launch actions ({@code play} / {@code join}) refuse to start
 * a second game while one is already launching or running ({@link LauncherCore#isGameRunning()})
 * and, before swapping the scene out for the launch-progress screen, give the current screen a
 * chance to confirm — so an in-progress Settings edit isn't silently discarded (see
 * {@code MCLauncherGuiController.mayLeaveForLaunch}).</p>
 *
 * <p>Install-time scheme registration is also still TODO. jpackage's per-platform install
 * scripts will need to declare {@code mmcl://} as a handled scheme:</p>
 * <ul>
 *     <li>Windows: registry keys under {@code HKCR\mmcl}.</li>
 *     <li>macOS: {@code CFBundleURLTypes} in {@code Info.plist}.</li>
 *     <li>Linux: {@code MimeType=x-scheme-handler/mmcl;} in the {@code .desktop} file.</li>
 * </ul>
 */
public final class LauncherUriHandler
{
    /**
     * The URI scheme used for deep-linking into the launcher.
     */
    public static final  String SCHEME        = "mmcl";

    /**
     * The prefix for URIs with the {@link #SCHEME}.
     */
    private static final String SCHEME_PREFIX = SCHEME + "://";

    /** Hosts whose modpack manifests we install without an extra confirmation prompt.
     *  These are the official Mica-controlled origins. Any other host the URI dispatcher
     *  sees triggers the untrusted-host confirmation dialog — a malicious phishing
     *  link emitting {@code mmcl://add?url=http://attacker/x.json} can no longer
     *  install silently. */
    private static final Set< String > TRUSTED_INSTALL_HOSTS = Set.of(
            "micauseaststorage.blob.core.windows.net" );

    /** Result of validating an install URL coming in over the {@code mmcl://} channel.
     *  Package-private (widened from {@code private}) so {@link LauncherUriHandlerClassifyInstallUrlTest}
     *  can exercise {@link #classifyInstallUrl(String)} directly without dragging in the
     *  JavaFX / GSON config machinery that {@link #confirmInstallUrl} depends on. */
    public enum InstallUrlVerdict
    {
        /** URL is well-formed https, host is on the trusted allowlist. Install silently. */
        ACCEPT_TRUSTED,
        /** URL is well-formed https but the host is unknown. Prompt the user before install. */
        REQUIRE_CONFIRMATION,
        /** URL is missing, malformed, non-https, contains control chars, etc. Refuse. */
        REJECT
    }

    /**
     * Private constructor to prevent instantiation of this utility class.
     */
    private LauncherUriHandler() { /* static-only */ }

    /**
     * Checks if the given string is a valid launcher URI.
     *
     * @param s the string to check
     * @return true if the string is a launcher URI, false otherwise
     */
    public static boolean isLauncherUri( String s )
    {
        return s != null && s.regionMatches( true, 0, SCHEME_PREFIX, 0, SCHEME_PREFIX.length() );
    }

    /**
     * Parses the URI and dispatches the corresponding action. Safe to call from any thread —
     * each action handler routes through {@link SystemUtilities#spawnNewTask} or the FX
     * thread as appropriate. Errors are logged and never propagated; a malformed URI from
     * an external link should never crash the launcher.
     *
     * @param uriString the URI string to handle
     */
    public static void handle( String uriString )
    {
        if ( !isLauncherUri( uriString ) ) {
            return;
        }
        // User-facing kill switch (settings: "URI handler enabled"). When off, all
        // mmcl:// URIs are dropped silently — same effect as the OS handing the URI
        // to a stub that does nothing. Lets paranoid / shared-workstation users
        // disable the entire deep-link attack surface without needing to unregister
        // the OS-level scheme. Defaults true so the website install flow keeps
        // working out of the box.
        if ( !ConfigManager.getUriHandlerEnabled() ) {
            Logger.logStd( LocalizationManager.get( "log.uriHandler.handlerDisabled" ) );
            return;
        }
        URI uri;
        try {
            uri = URI.create( uriString );
        }
        catch ( Exception e ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.uriHandler.malformedUri", uriString ) );
            return;
        }

        String action = uri.getHost();
        if ( action == null ) {
            // mmcl:add?... (no //) — URI parser puts everything after the colon in path/query.
            // Fall back to a manual extraction so authoring style is forgiving.
            String body = uriString.substring( SCHEME_PREFIX.length() );
            int q = body.indexOf( '?' );
            action = q < 0 ? body : body.substring( 0, q );
        }
        Map< String, String > params = parseQuery( uri.getRawQuery() );

        Logger.logDebug( LocalizationManager.format( "log.uriHandler.dispatch", action, String.valueOf( params ) ) );

        switch ( action.toLowerCase( Locale.ROOT ) ) {
            case "add"  -> handleAdd( params.get( "url" ) );
            case "play" -> handlePlay( params.get( "name" ) );
            case "join" -> handleJoin( params.get( "url" ), params.get( "vanilla" ) );
            case "open" -> handleOpen();
            default     -> Logger.logWarningSilent( LocalizationManager.format( "log.uriHandler.unknownAction", action ) );
        }
    }

    // =========================================================================================
    //  Action handlers
    // =========================================================================================

    /** {@code mmcl://add?url=...} — installs a modpack from its manifest URL. Toasts the
     *  result so the user sees feedback even if their attention has shifted away from the
     *  launcher window. Untrusted hosts trigger a confirmation prompt before install. */
    private static void handleAdd( String url )
    {
        if ( url == null || url.isBlank() ) {
            Logger.logWarningSilent( LocalizationManager.get( "log.uriHandler.addMissingUrl" ) );
            return;
        }
        SystemUtilities.spawnNewTask( () -> {
            if ( !confirmInstallUrl( url, LocalizationManager.get( "dialog.uri.confirmInstall.headerAdd" ) ) ) {
                return;
            }
            try {
                GameModPackManager.installModPackByURL( url );
                NotificationManager.success(
                        LocalizationManager.get( "notification.uri.modpackAdded.title" ),
                        LocalizationManager.get( "notification.uri.modpackAdded.body" ) );
                // Only refresh Main when the user is already on Main — yanking them
                // out of the Editor (loses unsaved work) / Settings / Browse / etc. is
                // worse UX than just letting the toast tell them the install succeeded.
                // The new pack's card paints next time they navigate to Main on their own.
                refreshMainIfCurrent();
            }
            catch ( Exception e ) {
                Logger.logError( LocalizationManager.format( "log.uriHandler.addInstallFailed", e.getMessage() ) );
                Logger.logThrowable( e );
                NotificationManager.error(
                        LocalizationManager.get( "notification.uri.modpackAddFailed.title" ),
                        LocalizationManager.get( "notification.uri.modpackAddFailed.body" ) );
            }
        } );
    }

    /** Refreshes the Main GUI by re-navigating to it, but only when it's the screen
     *  the user is currently on. Used after deep-link installs so the new pack's
     *  card paints in-place without yanking the user away from whatever else they
     *  were doing. */
    private static void refreshMainIfCurrent()
    {
        GUIUtilities.JFXPlatformRun( () -> {
            MCLauncherAbstractGui current = MCLauncherGuiController.getCurrentGuiOrNull();
            if ( !( current instanceof MCLauncherMainGui ) ) {
                return;
            }
            try {
                MCLauncherGuiController.goToMainGui();
            }
            catch ( Exception ignored ) { /* refresh is best-effort */ }
        } );
    }

    /** {@code mmcl://play?name=...} — launches an installed modpack by pack name or friendly
     *  name. Refuses gracefully if the pack isn't installed, prompting the user to add it first. */
    private static void handlePlay( String name )
    {
        if ( name == null || name.isBlank() ) {
            Logger.logWarningSilent( LocalizationManager.get( "log.uriHandler.playMissingName" ) );
            return;
        }
        SystemUtilities.spawnNewTask( () -> {
            GameModPack pack = GameModPackManager.getInstalledModPackByName( name );
            if ( pack == null ) {
                for ( GameModPack p : GameModPackManager.getInstalledModPacks() ) {
                    if ( name.equalsIgnoreCase( p.getFriendlyName() ) ) {
                        pack = p;
                        break;
                    }
                }
            }
            if ( pack == null ) {
                NotificationManager.warn(
                        LocalizationManager.get( "notification.uri.modpackNotInstalled.title" ),
                        LocalizationManager.format( "notification.uri.modpackNotInstalled.body", name ) );
                return;
            }
            if ( !readyToLaunchViaDeepLink() ) {
                return;
            }
            if ( !confirmDeepLinkLaunch( pack.getFriendlyName() ) ) {
                return;
            }
            LauncherCore.play( pack );
        } );
    }

    /** {@code mmcl://join?url=...} — install the modpack at the given manifest URL if it
     *  isn't already, then launch it. This is what Discord's "Join Game" button delivers
     *  via DiscordRpcUtility's onActivityJoin callback when a friend clicks to join a
     *  running session. Idempotent on the install step — if the friend already has the
     *  pack, install is a no-op and we go straight to play.
     *
     *  Vanilla flavor: {@code mmcl://join?vanilla=&lt;version-id&gt;} — install the Mojang
     *  vanilla version if needed, then launch it. Used for invite links built from
     *  vanilla-version packs in the main-menu context menu. */
    private static void handleJoin( String url, String vanillaVersionId )
    {
        if ( vanillaVersionId != null && !vanillaVersionId.isBlank() ) {
            handleJoinVanilla( vanillaVersionId );
            return;
        }
        if ( url == null || url.isBlank() ) {
            Logger.logWarningSilent( LocalizationManager.get( "log.uriHandler.joinMissingParam" ) );
            return;
        }
        SystemUtilities.spawnNewTask( () -> {
            // Gate the whole join up front: refuse if a game is already running, and confirm
            // leaving any screen with unsaved work (Settings). Done before the install too —
            // "join" means "play", so if we can't play there's no point installing in the
            // background; the user is told to close the running game first.
            if ( !readyToLaunchViaDeepLink() ) {
                return;
            }
            // If the pack is already installed at this URL, skip straight to play. Otherwise
            // install first, then play. installModPackByURL is itself idempotent — calling it
            // on an already-installed URL is a no-op.
            GameModPack existing = GameModPackManager.getInstalledModPackByURL( url );
            if ( existing != null ) {
                if ( !confirmJoinLaunch( existing.getFriendlyName(), url ) ) {
                    return;
                }
                LauncherCore.play( existing );
                return;
            }

            if ( !confirmInstallUrl( url, LocalizationManager.get( "dialog.uri.confirmInstall.headerJoin" ) ) ) {
                return;
            }
            try {
                GameModPackManager.installModPackByURL( url );
                NotificationManager.success(
                        LocalizationManager.get( "notification.uri.discordJoin.title" ),
                        LocalizationManager.get( "notification.uri.discordJoinModpack.body" ) );
            }
            catch ( Exception e ) {
                Logger.logError( LocalizationManager.format( "log.uriHandler.joinInstallFailed", e.getMessage() ) );
                Logger.logThrowable( e );
                NotificationManager.error(
                        LocalizationManager.get( "notification.uri.discordJoinFailed.title" ),
                        LocalizationManager.get( "notification.uri.discordJoinModpackFailed.body" ) );
                return;
            }

            // After install, the manager's installed-pack list should now contain the URL.
            GameModPack installed = GameModPackManager.getInstalledModPackByURL( url );
            if ( installed != null ) {
                // Installing is not consent to run: a pack from a trusted host installs without
                // a prompt, so the launch is confirmed on its own, naming where the pack is from.
                launchIfConfirmed( installed, pack -> confirmJoinLaunch( pack.getFriendlyName(), url ),
                                   LauncherCore::play );
            }
            else {
                Logger.logErrorSilent( LocalizationManager.get( "log.uriHandler.joinPackNotFound" ) );
            }
        } );
    }

    /** Handles {@code mmcl://join?vanilla=&lt;version-id&gt;} — installs the Mojang vanilla
     *  version if not already present, then launches it. */
    private static void handleJoinVanilla( String versionId )
    {
        if ( !isPlausibleVanillaId( versionId ) ) {
            refuseVanillaId( versionId );
            return;
        }
        SystemUtilities.spawnNewTask( () -> {
            if ( !readyToLaunchViaDeepLink() ) {
                return;
            }
            // Only a version Mojang lists is asked about, and only it is ever recorded as
            // installed: a made-up id would otherwise stay in the config as a broken entry.
            java.util.List< com.google.gson.JsonObject > versions =
                    com.micatechnologies.minecraft.launcher.game.modpack.VanillaVersionManager.getAllVersions();
            if ( versions.isEmpty() ) {
                NotificationManager.error(
                        LocalizationManager.get( "notification.uri.discordJoinFailed.title" ),
                        LocalizationManager.get( "notification.uri.vanillaListUnavailable.body" ) );
                return;
            }
            if ( !isListedVanillaId( versionId, versions ) ) {
                refuseVanillaId( versionId );
                return;
            }
            if ( !confirmDeepLinkLaunch(
                    LocalizationManager.format( "dialog.uri.confirmLaunch.vanillaName", versionId ) ) ) {
                return;
            }
            try {
                if ( !com.micatechnologies.minecraft.launcher.game.modpack.VanillaVersionManager
                        .isInstalled( versionId ) ) {
                    com.micatechnologies.minecraft.launcher.game.modpack.VanillaVersionManager
                            .installVersion( versionId );
                    NotificationManager.success(
                            LocalizationManager.get( "notification.uri.discordJoin.title" ),
                            LocalizationManager.format( "notification.uri.discordJoinVanilla.body", versionId ) );
                }
                GameModPack vanilla = GameModPack.createVanillaModPack( versionId );
                LauncherCore.play( vanilla );
            }
            catch ( Exception e ) {
                Logger.logError( LocalizationManager.format( "log.uriHandler.joinVanillaFailed", versionId, e.getMessage() ) );
                Logger.logThrowable( e );
                NotificationManager.error(
                        LocalizationManager.get( "notification.uri.discordJoinFailed.title" ),
                        LocalizationManager.format( "notification.uri.discordJoinVanillaFailed.body", versionId ) );
            }
        } );
    }

    /**
     * Reports whether a {@code vanilla=} value looks like a Minecraft version id: 1 to 64
     * characters, starting with a letter or digit, of letters, digits, {@code . _ -} and space,
     * and never {@code ..}.
     *
     * @param versionId the value from the link
     *
     * @return {@code true} when it is worth looking up
     *
     * @since 2026.12
     */
    static boolean isPlausibleVanillaId( String versionId )
    {
        return versionId != null && versionId.matches( "[A-Za-z0-9][A-Za-z0-9._ -]{0,63}" )
                && !versionId.contains( ".." );
    }

    /**
     * Reports whether Mojang's version list holds a version with exactly this id.
     *
     * @param versionId the id from the link
     * @param versions  the version list's entries
     *
     * @return {@code true} when listed
     *
     * @since 2026.12
     */
    static boolean isListedVanillaId( String versionId, java.util.List< com.google.gson.JsonObject > versions )
    {
        if ( versionId == null || versions == null ) {
            return false;
        }
        for ( com.google.gson.JsonObject version : versions ) {
            com.google.gson.JsonElement id = version == null ? null : version.get( "id" );
            if ( id != null && id.isJsonPrimitive() && versionId.equals( id.getAsString() ) ) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tells the user a join link named a version the launcher does not know, and ignores it.
     *
     * @param versionId the id from the link
     */
    private static void refuseVanillaId( String versionId )
    {
        String shown = UntrustedText.value( versionId == null ? "" : versionId );
        Logger.logWarningSilent( LocalizationManager.format( "log.uriHandler.refuseVanillaId", shown ) );
        NotificationManager.error(
                LocalizationManager.get( "notification.uri.discordJoinFailed.title" ),
                LocalizationManager.format( "notification.uri.vanillaUnknown.body", shown ) );
    }

    /**
     * Confirms starting a pack from a join link, naming the host its manifest comes from.
     * Asked even right after the link installed the pack: an install from a trusted host is
     * not confirmed, and installing is not agreement to run the pack.
     *
     * @param packDisplayName the pack's name
     * @param url             the pack's manifest URL
     *
     * @return {@code true} to launch
     */
    private static boolean confirmJoinLaunch( String packDisplayName, String url )
    {
        String name = ( packDisplayName == null || packDisplayName.isBlank() )
                ? LocalizationManager.get( "dialog.uri.confirmLaunch.unknownPack" )
                : packDisplayName;
        int answer = GUIUtilities.showQuestionMessage(
                LocalizationManager.get( "dialog.uri.confirmLaunch.title" ),
                joinLaunchHeader( name, url ),
                LocalizationManager.get( "dialog.uri.confirmLaunch.body" ),
                LocalizationManager.get( "dialog.uri.confirmLaunch.button.launch" ),
                LocalizationManager.get( "dialog.button.cancel" ),
                MCLauncherGuiController.getTopStageOrNull() );
        if ( answer != 1 ) {
            Logger.logStd( LocalizationManager.format( "log.uriHandler.userDeclinedLaunch", name ) );
            return false;
        }
        return true;
    }

    /**
     * Starts a pack only when the confirmation agrees.
     *
     * @param pack    the pack
     * @param confirm asks the user
     * @param launch  starts the pack
     * @param <P>     the pack type
     *
     * @return {@code true} when the pack was started
     *
     * @since 2026.12
     */
    static < P > boolean launchIfConfirmed( P pack, java.util.function.Predicate< P > confirm,
                                            java.util.function.Consumer< P > launch )
    {
        if ( pack == null || !confirm.test( pack ) ) {
            return false;
        }
        launch.accept( pack );
        return true;
    }

    /** Most characters of the pack name in the join confirmation's header. */
    static final int JOIN_NAME_MAX_CHARS = 60;

    /** Most characters of the host in the join confirmation's header; a longer one keeps its end. */
    static final int JOIN_HOST_MAX_CHARS = 120;

    /**
     * Builds the join confirmation's header. The pack name comes from the pack and is capped
     * first, so it can never push the host, which says where the pack comes from, out of the
     * header. A very long host keeps its end, where the registered domain is.
     *
     * @param packName the pack's name
     * @param url      the pack's manifest URL
     *
     * @return the header text
     *
     * @since 2026.12
     */
    static String joinLaunchHeader( String packName, String url )
    {
        String name = UntrustedText.singleLine( packName == null ? "" : packName, JOIN_NAME_MAX_CHARS );
        String host = hostOf( url );
        if ( host != null && host.length() > JOIN_HOST_MAX_CHARS ) {
            host = "\u2026" + host.substring( host.length() - JOIN_HOST_MAX_CHARS );
        }
        return LocalizationManager.format( "dialog.uri.confirmJoin.header", name, host );
    }

    /** {@code mmcl://open} — bring the launcher to focus. Useful as a "click to surface me"
     *  link from elsewhere in the user's workflow. */
    private static void handleOpen()
    {
        GUIUtilities.JFXPlatformRun( MCLauncherGuiController::requestFocus );
    }

    // =========================================================================================
    //  Helpers
    // =========================================================================================

    /**
     * Pre-launch gate shared by the {@code play} / {@code join} deep-link actions. Returns
     * {@code true} only when a deep-link launch may proceed:
     * <ul>
     *     <li><b>Refuses</b> (with a toast + window surface) when a game is already launching
     *         or running — the launcher drives a single game session at a time, and silently
     *         stacking a second launch would clobber the progress GUI and risk two JVMs
     *         contending over the same install directory. This is the "at least when it's not
     *         running a game already" guard.</li>
     *     <li><b>Confirms navigating away</b> from the current screen, so an in-progress
     *         Settings edit isn't silently discarded when the launch swaps the scene out for
     *         the launch-progress screen. Screens with no unsaved work allow it instantly.</li>
     * </ul>
     *
     * <p>Must be called from a worker thread — the unsaved-changes prompt blocks until the
     * user answers. All deep-link launch handlers already run inside
     * {@link SystemUtilities#spawnNewTask}, satisfying this.</p>
     *
     * @return {@code true} to proceed with the launch, {@code false} to abort it
     */
    private static boolean readyToLaunchViaDeepLink()
    {
        if ( LauncherCore.isGameRunning() ) {
            Logger.logStd( LocalizationManager.get( "log.uriHandler.refuseGameRunning" ) );
            NotificationManager.warn(
                    LocalizationManager.get( "notification.uri.gameRunning.title" ),
                    LocalizationManager.get( "notification.uri.gameRunning.body" ) );
            // Surface the launcher so the user sees the in-progress game / progress window and
            // understands why the deep-link didn't kick off a second launch.
            GUIUtilities.JFXPlatformRun( MCLauncherGuiController::requestFocus );
            return false;
        }
        // Also refuses on screens that lock navigation (login, mid-operation progress), so a
        // link can't launch a game before anyone has signed in.
        if ( !MCLauncherGuiController.mayLeaveForLaunch() ) {
            Logger.logStd( LocalizationManager.get( "log.uriHandler.launchCancelledUnsaved" ) );
            return false;
        }
        return true;
    }

    /**
     * Confirmation prompt shown before a {@code mmcl://play} / {@code join} deep
     * link starts a game. These links can be triggered by any web page (pack
     * names are guessable/enumerable) or by any same-UID process forwarding over
     * the single-instance IPC channel, and launching a modpack runs that pack's
     * mod code on the user's machine — so an explicit consent gate turns a
     * drive-by launch into a deliberate one. The launcher's own in-app Play
     * actions don't route through here, so this only ever fires for external
     * deep links. Users who want to disable deep links entirely already have the
     * {@code getUriHandlerEnabled()} kill switch.
     *
     * <p>Threading: blocks the calling worker task until the user answers (the
     * dialog runs on the FX thread). All deep-link launch handlers run inside
     * {@link SystemUtilities#spawnNewTask}, satisfying this.</p>
     *
     * @param packDisplayName friendly name of the pack/version being launched
     *
     * @return {@code true} to proceed with the launch, {@code false} to abort
     */
    private static boolean confirmDeepLinkLaunch( String packDisplayName )
    {
        String name = ( packDisplayName == null || packDisplayName.isBlank() )
                ? LocalizationManager.get( "dialog.uri.confirmLaunch.unknownPack" )
                : packDisplayName;
        int answer = GUIUtilities.showQuestionMessage(
                LocalizationManager.get( "dialog.uri.confirmLaunch.title" ),
                LocalizationManager.format( "dialog.uri.confirmLaunch.header", name ),
                LocalizationManager.get( "dialog.uri.confirmLaunch.body" ),
                LocalizationManager.get( "dialog.uri.confirmLaunch.button.launch" ),
                LocalizationManager.get( "dialog.button.cancel" ),
                MCLauncherGuiController.getTopStageOrNull() );
        // showQuestionMessage returns 1 for the first button (Launch); anything
        // else (Cancel / dismiss) aborts.
        if ( answer != 1 ) {
            Logger.logStd( LocalizationManager.format( "log.uriHandler.userDeclinedLaunch", name ) );
            return false;
        }
        return true;
    }

    /**
     * Validates an install URL coming in over the {@code mmcl://} channel and (if the
     * host is untrusted) prompts the user. Returns {@code true} only if the URL is safe
     * to hand to {@link GameModPackManager#installModPackByURL}.
     *
     * <p>Threading: this method blocks the calling background task until the user
     * answers the prompt. The dialog itself runs on the FX thread via
     * {@link GUIUtilities#showQuestionMessage}. Callers must therefore be invoked
     * from a worker thread (which both {@code handleAdd} and {@code handleJoin} already
     * are via {@code SystemUtilities.spawnNewTask}).
     */
    private static boolean confirmInstallUrl( String url, String headerText )
    {
        InstallUrlVerdict verdict = classifyInstallUrl( url );
        switch ( verdict ) {
            case ACCEPT_TRUSTED:
                return true;
            case REJECT:
                Logger.logWarningSilent( LocalizationManager.format( "log.uriHandler.refuseInstallUrl", url ) );
                NotificationManager.error(
                        LocalizationManager.get( "notification.uri.unsafeLink.title" ),
                        LocalizationManager.get( "notification.uri.unsafeLink.body" ) );
                return false;
            case REQUIRE_CONFIRMATION:
            default:
                String host = hostOf( url );
                int answer = GUIUtilities.showQuestionMessage(
                        LocalizationManager.get( "dialog.uri.confirmInstall.title" ),
                        headerText,
                        LocalizationManager.format( "dialog.uri.confirmInstall.body", host ),
                        LocalizationManager.get( "dialog.uri.confirmInstall.button.install" ),
                        LocalizationManager.get( "dialog.button.cancel" ),
                        MCLauncherGuiController.getTopStageOrNull() );
                // showQuestionMessage returns 1 for the first button (Install), 2 for the
                // second, 0 for Cancel / dismiss. Anything other than 1 = refuse.
                if ( answer != 1 ) {
                    Logger.logStd( LocalizationManager.format( "log.uriHandler.userDeclinedInstall", host ) );
                    return false;
                }
                return true;
        }
    }

    /**
     * Pure-function URL classifier used by {@link #confirmInstallUrl(String, String)}.
     * Decoupled so future tests / additional entry points can reuse it.
     *
     * <p>Package-private (widened from {@code private}) so it can be unit-tested directly.</p>
     */
    // Public so the MCP install tool can apply the same gate the mmcl:// handler does,
    // before any consent prompt. Behaviour is unchanged; only the visibility widened.
    public static InstallUrlVerdict classifyInstallUrl( String url )
    {
        if ( url == null || url.isBlank() ) {
            return InstallUrlVerdict.REJECT;
        }
        // Reject control chars — protects against header / multi-line smuggling tricks
        // that could survive a poorly-validated downstream consumer.
        for ( int i = 0; i < url.length(); i++ ) {
            char c = url.charAt( i );
            if ( c < 0x20 || c == 0x7F ) {
                return InstallUrlVerdict.REJECT;
            }
        }
        URI parsed;
        try {
            parsed = URI.create( url );
        }
        catch ( Exception e ) {
            return InstallUrlVerdict.REJECT;
        }
        String scheme = parsed.getScheme();
        if ( scheme == null || !scheme.equalsIgnoreCase( "https" ) ) {
            return InstallUrlVerdict.REJECT;
        }
        String host = parsed.getHost();
        if ( host == null || host.isBlank() ) {
            return InstallUrlVerdict.REJECT;
        }
        // A user name or password before the host has no place in a pack link, and it lets the
        // start of a long URL read like a different host than the one it names.
        if ( parsed.getRawUserInfo() != null ) {
            return InstallUrlVerdict.REJECT;
        }
        if ( TRUSTED_INSTALL_HOSTS.contains( host.toLowerCase( Locale.ROOT ) ) ) {
            return InstallUrlVerdict.ACCEPT_TRUSTED;
        }
        return InstallUrlVerdict.REQUIRE_CONFIRMATION;
    }

    /** Returns the host of a URL string for display in the confirmation prompt, falling
     *  back to the raw URL on parse failure.
     *
     * <p>Package-private (widened from {@code private}) so it can be unit-tested directly.</p> */
    static String hostOf( String url )
    {
        try {
            URI parsed = URI.create( url );
            String h = parsed.getHost();
            return h != null && !h.isBlank() ? h : url;
        }
        catch ( Exception e ) {
            return url;
        }
    }

    /** Decodes a {@code key1=value1&key2=value2} query string into a map. Both keys and
     *  values are URL-decoded. Empty / null query → empty map.
     *
     * <p>Package-private (widened from {@code private}) so it can be unit-tested directly.</p> */
    static Map< String, String > parseQuery( String query )
    {
        Map< String, String > out = new HashMap<>();
        if ( query == null || query.isEmpty() ) {
            return out;
        }
        for ( String part : query.split( "&" ) ) {
            if ( part.isEmpty() ) {
                continue;
            }
            int eq = part.indexOf( '=' );
            String rawKey   = eq < 0 ? part : part.substring( 0, eq );
            String rawValue = eq < 0 ? ""   : part.substring( eq + 1 );
            try {
                String key   = URLDecoder.decode( rawKey,   StandardCharsets.UTF_8 );
                String value = URLDecoder.decode( rawValue, StandardCharsets.UTF_8 );
                out.put( key, value );
            }
            catch ( Exception ignored ) {
                // Skip malformed pair; don't fail the whole parse.
            }
        }
        return out;
    }
}
