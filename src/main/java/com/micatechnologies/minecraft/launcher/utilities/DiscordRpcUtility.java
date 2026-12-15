/*
 * Copyright (c) 2021 Mica Technologies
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

import com.google.gson.JsonObject;
import com.jagrosh.discordipc.IPCClient;
import com.jagrosh.discordipc.IPCListener;
import com.jagrosh.discordipc.entities.ActivityType;
import com.jagrosh.discordipc.entities.Packet;
import com.jagrosh.discordipc.entities.PartyPrivacy;
import com.jagrosh.discordipc.entities.RichPresence;
import com.jagrosh.discordipc.entities.User;
import com.micatechnologies.minecraft.launcher.config.ConfigManager;
import com.micatechnologies.minecraft.launcher.consts.LauncherConstants;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.game.modpack.GameModPack;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Utility class for managing Discord Rich Presence (RPC) functionality within the Minecraft launcher.
 */
public class DiscordRpcUtility
{
    /**
     * Discord application client ID. The production launcher and the dev launcher currently
     * share the same Discord app — a separate dev app would let dev sessions show up as their
     * own identity (and keep dev join-secret traffic out of the prod app's analytics) but
     * isn't required for RPC to work. If a dev app is set up later, gate this on
     * {@link LauncherConstants#LAUNCHER_IS_DEV}.
     */
    private static final long CLIENT_ID = 841860482029846528L;

    /**
     * Discord enforces a 128-byte limit on the joinSecret field. A typical modpack manifest
     * URL plus the {@code mmcl://join?url=...} envelope fits comfortably; pathologically long
     * URLs (e.g. with deep query strings) would silently truncate or be rejected — checked
     * here so we skip the party fields rather than send a broken presence.
     */
    private static final int DISCORD_SECRET_MAX_BYTES = 128;

    /**
     * The Discord IPC client instance used for managing RPC connections.
     */
    private static IPCClient discordRpcClient = null;

    /**
     * Stable per-launch party ID. Discord groups RPC users by partyId for the "X is in a
     * party of 1/4" UI; one ID per launcher process makes the user's status look consistent
     * across screen transitions instead of churning every time the presence updates.
     */
    private static final String PARTY_ID = UUID.randomUUID().toString();

    /**
     * Most-recent join-enabled presence info, captured so we can re-send the presence with
     * party + join secret intact on every {@link #setRichPresence} call. The wrapping pieces
     * (state, details, images, timestamp) change frequently from screen-to-screen, but join
     * data is sticky for the duration of a play session.
     */
    private static volatile String currentJoinSecret = null;
    private static volatile int    currentPartySize  = 0;
    private static volatile int    currentPartyMax   = 0;

    /**
     * Initializes the Discord RPC client if it is enabled in the configuration.
     */
    private static void init() {
        if ( ConfigManager.getDiscordRpcEnable() ) {
            try {
                discordRpcClient = new IPCClient( CLIENT_ID );
                discordRpcClient.setListener( new IPCListener()
                {
                    @Override
                    public void onPacketSent( IPCClient ipcClient, Packet packet ) {

                    }

                    @Override
                    public void onPacketReceived( IPCClient ipcClient, Packet packet ) {

                    }

                    @Override
                    public void onActivityJoin( IPCClient ipcClient, String joinSecret )
                    {
                        // Discord's "Join Game" button hands us the joinSecret the host
                        // set on their own presence. We use the launcher's mmcl:// scheme
                        // as the wire format, so this is just a deep-link delivered via
                        // the Discord IPC channel instead of via the OS scheme handler.
                        // Routes through the same dispatcher as cold-start argv URIs.
                        Logger.logStd( LocalizationManager.format( "log.discordRpc.joinReceived",
                                                                   describeJoinSecret( joinSecret ) ) );
                        try {
                            if ( LauncherUriHandler.isLauncherUri( joinSecret ) ) {
                                LauncherUriHandler.handle( joinSecret );
                            }
                            else {
                                Logger.logWarningSilent(
                                        LocalizationManager.format( "log.discordRpc.joinNotRecognized",
                                                                    describeJoinSecret( joinSecret ) ) );
                            }
                        }
                        catch ( Throwable t ) {
                            Logger.logWarningSilent( LocalizationManager.get( "log.discordRpc.joinHandleFailed" ) );
                            Logger.logThrowable( t );
                        }
                    }

                    @Override
                    public void onActivitySpectate( IPCClient ipcClient, String s ) {
                    }

                    @Override
                    public void onActivityJoinRequest( IPCClient ipcClient, String s, User user ) {
                        // "Ask to Join" support: the host receives a request from `user` and
                        // can accept/reject. Not implemented — would need a notification +
                        // confirmation prompt UI. Direct join via setJoinSecret is enough for
                        // the common "send this friend my invite link" case.
                    }

                    @Override
                    public void onReady( IPCClient client )
                    {
                        // ActivityType is required since DiscordIPC 0.10+ — RichPresence.toJson()
                        // dereferences it unconditionally, so an unset value NPEs.
                        RichPresence.Builder builder = new RichPresence.Builder();
                        builder.setActivityType( ActivityType.Playing )
                               .setState( LocalizationManager.get( "discordRpc.state.inMenus" ) )
                               .setDetails( LocalizationManager.get( "discordRpc.details.loading" ) )
                               .setStartTimestamp( OffsetDateTime.now().toEpochSecond() )
                               .setLargeImage( "mica_minecraft_launcher", LocalizationManager.get( "discordRpc.image.launcher" ) )
                               .setSmallImage( "mica_minecraft_launcher", LocalizationManager.get( "discordRpc.image.launcher" ) );
                        client.sendRichPresence( builder.build() );
                    }

                    @Override
                    public void onClose( IPCClient ipcClient, JsonObject jsonObject ) {

                    }

                    @Override
                    public void onDisconnect( IPCClient ipcClient, Throwable throwable ) {

                    }
                } );
                // Connect only when every Discord endpoint belongs to this account: another
                // account on the computer could otherwise stand in for Discord.
                java.util.Optional< String > foreign = DiscordEndpointCheck.firstForeignEndpoint();
                if ( foreign.isPresent() ) {
                    Logger.logWarningSilent( LocalizationManager.format( "log.discordRpc.endpointNotOwned",
                                                                         foreign.get() ) );
                    discordRpcClient = null;
                    return;
                }
                discordRpcClient.connect();
            }
            catch ( Exception e ) {
                Logger.logWarningSilent( LocalizationManager.get( "log.discordRpc.setupFailed" ) );
                Logger.logThrowable( e );
            }
        }
    }

    /**
     * Sets the rich presence for the Discord client.
     *
     * @param state          the state to display in the rich presence
     * @param details        the details to display in the rich presence
     * @param startTimestamp the start timestamp of the activity
     * @param largeImageKey  the key for the large image to display
     * @param largeImageText the text for the large image
     * @param smallImageKey  the key for the small image to display
     * @param smallImageText the text for the small image
     */
    public static void setRichPresence( String state,
                                        String details,
                                        OffsetDateTime startTimestamp,
                                        String largeImageKey,
                                        String largeImageText,
                                        String smallImageKey,
                                        String smallImageText )
    {
        if ( ConfigManager.getDiscordRpcEnable() ) {
            // Init if required
            if ( discordRpcClient == null ) {
                init();
            }

            // Set rich presence if possible
            if ( discordRpcClient != null ) {
                try {
                    // ActivityType is required since DiscordIPC 0.10+ (see onReady note).
                    RichPresence.Builder builder = new RichPresence.Builder();
                    builder.setActivityType( ActivityType.Playing )
                           .setState( state )
                           .setDetails( details )
                           .setStartTimestamp( startTimestamp.toEpochSecond() )
                           .setLargeImage( largeImageKey, largeImageText )
                           .setSmallImage( smallImageKey, smallImageText );

                    // Re-apply the most recent join party data on every presence update so
                    // the "Join Game" button stays available as the user moves between
                    // screens. Cleared by setMenuPresence so menu states don't show as
                    // joinable.
                    String joinSecret = currentJoinSecret;
                    if ( joinSecret != null ) {
                        builder.setParty( PARTY_ID, currentPartySize, currentPartyMax, PartyPrivacy.Public );
                        builder.setJoinSecret( joinSecret );
                    }

                    discordRpcClient.sendRichPresence( builder.build() );
                }
                catch ( Exception e ) {
                    Logger.logWarningSilent( LocalizationManager.get( "log.discordRpc.updateFailed" ) );
                    Logger.logThrowable( e );
                }
            }
        }
    }

    /**
     * Sets the rich presence to a standard "In Menus" state with the specified screen detail.
     * Also clears any in-flight join party data — friends shouldn't see a "Join Game" button
     * for a user who's just sitting in the launcher menus.
     *
     * @param screenName the screen name to display (e.g., "Selecting a Mod Pack", "Settings")
     */
    public static void setMenuPresence( String screenName )
    {
        // While a game runs, presence shows that game (see RunningGameFollower); browsing the
        // launcher's screens meanwhile mustn't flip it back to "In menus".
        for ( var session : com.micatechnologies.minecraft.launcher.game.session.GameSessionRegistry.get().active() ) {
            if ( session.phase() == com.micatechnologies.minecraft.launcher.game.session.GameSession.Phase.RUNNING ) {
                return;
            }
        }
        clearJoinParty();
        setRichPresence( LocalizationManager.get( "discordRpc.state.inMenus" ), screenName, OffsetDateTime.now(),
                          "mica_minecraft_launcher", LocalizationManager.get( "discordRpc.image.launcher" ),
                          "clipboard", screenName );
    }

    /**
     * Sets the rich presence to an "In Game" state for the specified modpack. If the modpack uses custom Discord RPC,
     * this method exits the launcher's RPC connection so the game's own RPC can take over.
     *
     * @param packName        the modpack name
     * @param customDiscordRpc true if the modpack provides its own Discord RPC
     */
    public static void setGamePresence( String packName, boolean customDiscordRpc )
    {
        setGamePresence( packName, customDiscordRpc, null );
    }

    /**
     * Sets the rich presence to an "In Game" state for the specified modpack, with an optional
     * join-invite payload that lets Discord friends click the "Join Game" button on the user's
     * presence to install + launch the same modpack on their own machine.
     *
     * <p>The join secret is delivered to the receiving launcher's Discord IPC client as-is —
     * we encode it as an {@code mmcl://join?url=...} URI so the receiver can route it through
     * {@link LauncherUriHandler} (the same dispatcher used by argv-delivered scheme links
     * from the website). If the modpack uses its own custom Discord RPC, this method exits
     * the launcher's RPC client so the game can take over (no party/invite data).</p>
     *
     * @param packName         the modpack name
     * @param customDiscordRpc true if the modpack provides its own Discord RPC
     * @param manifestUrl      the modpack's manifest URL, used to build the join invite — pass
     *                         {@code null} to disable the join button for this presence
     */
    public static void setGamePresence( String packName, boolean customDiscordRpc, String manifestUrl )
    {
        if ( customDiscordRpc ) {
            exit();
            return;
        }

        // Stage the join party data so setRichPresence picks it up. Built only when:
        //   - the user has Discord invites enabled in settings, AND
        //   - a manifest URL is available, AND
        //   - the resulting joinSecret fits Discord's 128-byte limit
        // Long URLs and disabled-invites states both degrade gracefully to a join-less
        // presence rather than getting truncated or fighting the user's preference.
        if ( ConfigManager.getDiscordInvitesEnable()
                && manifestUrl != null && !manifestUrl.isBlank() ) {
            String secret = buildJoinSecret( manifestUrl );
            if ( secret != null ) {
                currentJoinSecret = secret;
                currentPartySize = 1;
                // Discord requires partyMax > partySize for the "Join" button to render. Pick a
                // small but plausible cap — modpacks don't impose an actual ceiling on coplayers,
                // but Discord's UI needs a finite number to show "1/N" alongside the presence.
                currentPartyMax = 4;
            }
            else {
                Logger.logWarningSilent( LocalizationManager.format( "log.discordRpc.joinSecretTooLong",
                                                                     DISCORD_SECRET_MAX_BYTES ) );
                clearJoinParty();
            }
        }
        else {
            clearJoinParty();
        }

        setRichPresence( LocalizationManager.get( "discordRpc.state.inGame" ),
                          LocalizationManager.format( "discordRpc.details.modPack", sanitizePresenceField( packName ) ),
                          OffsetDateTime.now(),
                          "mica_minecraft_launcher", LocalizationManager.get( "discordRpc.image.launcher" ),
                          "game", LocalizationManager.get( "discordRpc.image.inGame" ) );
    }

    /**
     * Strips control characters (incl. CR/LF/NUL) and caps the length of a
     * server-supplied string before it's sent as a Discord rich-presence field.
     * The DiscordIPC library handles JSON escaping for ordinary text, but a
     * manifest with a pack name containing literal newlines would still render
     * across multiple visual lines in the Discord activity card (giving the
     * attacker a few free lines of social-engineering surface in any viewer's
     * Discord client). The 96-char cap stays well under Discord's 128-byte
     * details limit even after the {@code "Mod Pack: "} prefix is added by
     * the caller.
     *
     * @param value the string to sanitize
     * @return the sanitized string
     */
    private static String sanitizePresenceField( String value )
    {
        if ( value == null || value.isEmpty() ) {
            return "";
        }
        int cap = Math.min( value.length(), 96 );
        StringBuilder out = new StringBuilder( cap );
        for ( int i = 0; i < cap; i++ ) {
            char c = value.charAt( i );
            if ( c < 0x20 || c == 0x7F ) {
                continue;
            }
            out.append( c );
        }
        return out.toString();
    }

    /**
     * Convenience overload that pulls the manifest URL straight off a {@link GameModPack}.
     *
     * @param pack the modpack to set the presence for
     */
    public static void setGamePresence( GameModPack pack )
    {
        if ( pack == null ) return;
        setGamePresence( pack.getPackName(), pack.getCustomDiscordRpc(), pack.getManifestUrl() );
    }

    /** Clears in-flight join party data — friends won't see a "Join Game" button on the next
     *  presence update. */
    private static void clearJoinParty()
    {
        currentJoinSecret = null;
        currentPartySize = 0;
        currentPartyMax = 0;
    }

    /**
     * Builds the {@code mmcl://join?url=...} join secret for a modpack manifest URL, returning
     * {@code null} if the resulting secret would exceed Discord's 128-byte joinSecret limit, or
     * if the URL carries a query string or fragment. The secret goes to anyone who presses Join,
     * and a query is where a private link keeps its access token.
     *
     * @param manifestUrl the modpack's manifest URL
     * @return the join secret, or null if it may not be offered
     */
    static String buildJoinSecret( String manifestUrl )
    {
        if ( !isShareableManifestUrl( manifestUrl ) ) return null;
        try {
            java.net.URI uri = new java.net.URI( manifestUrl.trim() );
            if ( uri.getRawQuery() != null || uri.getRawFragment() != null ) return null;
        }
        catch ( java.net.URISyntaxException e ) {
            return null;
        }
        String secret = buildInviteLink( manifestUrl );
        if ( secret == null ) return null;
        if ( secret.getBytes( StandardCharsets.UTF_8 ).length > DISCORD_SECRET_MAX_BYTES ) {
            return null;
        }
        return secret;
    }

    /**
     * Describes a received join secret for the log without its full text: the manifest host
     * when it is a launcher join link, otherwise only its length.
     *
     * @param joinSecret the secret Discord delivered
     * @return a short description that is safe to log
     */
    static String describeJoinSecret( String joinSecret )
    {
        if ( joinSecret == null ) return LocalizationManager.format( "log.discordRpc.joinSecretLength", 0 );
        try {
            java.net.URI outer = new java.net.URI( joinSecret.trim() );
            String query = outer.getRawQuery();
            if ( query != null ) {
                for ( String part : query.split( "&" ) ) {
                    if ( part.startsWith( "url=" ) ) {
                        String inner = java.net.URLDecoder.decode( part.substring( 4 ), StandardCharsets.UTF_8 );
                        String host = new java.net.URI( inner.trim() ).getHost();
                        if ( host != null ) return LocalizationManager.format( "log.discordRpc.joinSecretHost", host );
                    }
                }
            }
        }
        catch ( java.net.URISyntaxException | IllegalArgumentException e ) {
            // fall through to the length-only description
        }
        return LocalizationManager.format( "log.discordRpc.joinSecretLength", joinSecret.length() );
    }

    /**
     * Whether a manifest URL may be shared with other people: an https URL with no user name
     * or password in it. A {@code file:} URL of an imported pack names a file on this
     * computer (and the account name in its path), and is of no use to anyone else.
     *
     * @param manifestUrl the manifest URL
     *
     * @return {@code true} when it can go in an invite
     *
     * @since 2026.12
     */
    static boolean isShareableManifestUrl( String manifestUrl )
    {
        if ( manifestUrl == null || manifestUrl.isBlank() ) return false;
        try {
            java.net.URI uri = new java.net.URI( manifestUrl.trim() );
            return "https".equalsIgnoreCase( uri.getScheme() ) && uri.getHost() != null
                    && uri.getRawUserInfo() == null;
        }
        catch ( java.net.URISyntaxException e ) {
            return false;
        }
    }

    /**
     * Builds the {@code mmcl://join?url=...} deep-link the user can hand to a friend (paste
     * in Discord chat, share elsewhere) to install + launch a modpack on their machine.
     * Same wire format as the Discord joinSecret but without the 128-byte length cap —
     * non-Discord channels don't have that restriction.
     *
     * @param manifestUrl the modpack's manifest URL
     * @return the invite URL, or {@code null} if the manifest URL is not a shareable https URL
     */
    public static String buildInviteLink( String manifestUrl )
    {
        if ( !isShareableManifestUrl( manifestUrl ) ) return null;
        String encoded = URLEncoder.encode( manifestUrl, StandardCharsets.UTF_8 );
        return LauncherUriHandler.SCHEME + "://join?url=" + encoded;
    }

    /**
     * Builds a join deep-link from a {@link GameModPack}, handling both flavors:
     * modpacks (manifest URL → {@code mmcl://join?url=...}) and vanilla Minecraft versions
     * ({@code mmcl://join?vanilla=&lt;version-id&gt;} so the receiver's launcher can install
     * the matching Mojang version on demand).
     *
     * @param pack the pack to build the invite for
     * @return the invite URL, or {@code null} if the pack has neither a manifest URL nor a
     *         vanilla version ID (e.g. a failed-load placeholder pack)
     */
    public static String buildInviteLinkFromPack( GameModPack pack )
    {
        if ( pack == null ) return null;
        if ( pack.isVanillaVersion() ) {
            // getMinecraftVersion() declares ModpackException for the Forge branch, but for
            // vanilla packs it just returns the vanillaMinecraftVersion field — never throws.
            // Catch anyway so we degrade to null rather than propagating an unexpected error.
            try {
                String version = pack.getMinecraftVersion();
                if ( version != null && !version.isBlank() ) {
                    String encoded = URLEncoder.encode( version, StandardCharsets.UTF_8 );
                    return LauncherUriHandler.SCHEME + "://join?vanilla=" + encoded;
                }
            }
            catch ( Exception ignored ) {
                // Fall through to manifest-URL path
            }
        }
        return buildInviteLink( pack.getManifestUrl() );
    }

    /**
     * Exits the Discord RPC connection and clears any cached party data.
     */
    public static void exit() {
        if ( discordRpcClient != null ) {
            try {
                // IPCClient.close() just shuts the pipe — it doesn't tell Discord to clear
                // the activity. Discord's own grace window for noticing the IPC disconnect
                // and wiping a stale presence is several seconds, but on a fast app exit
                // (closeApp → System.exit) the process is gone before Discord notices,
                // leaving the user's status stuck at the launcher's last state ("In Menus"
                // / "In Game") indefinitely.
                //
                // The clearing dance is intentionally redundant — Discord has been observed
                // to ignore the bare-null version under specific client states, so we send
                // both a null and an empty RichPresence, then wait long enough for the
                // named-pipe writes to actually reach Discord before tearing the pipe down.
                //
                //   * sendRichPresence(null)  → CDAGaming's library serializes this as
                //     {"cmd":"SET_ACTIVITY","args":{"pid":<pid>}} (no "activity" field).
                //     Most Discord client versions treat this as "clear activity now".
                //   * sendRichPresence(empty) → {"cmd":"SET_ACTIVITY","args":{"pid":<pid>,
                //     "activity":{}}}. Some client versions only honor the explicit
                //     activity-cleared shape rather than the implicit no-field one.
                //   * 500ms sleep            → Discord's pipe reader is async; the
                //     previous 150ms occasionally raced the close() and Discord never
                //     got a chance to process the clear.
                try { discordRpcClient.sendRichPresence( null ); }
                catch ( Exception ignored ) { /* best-effort */ }
                try {
                    discordRpcClient.sendRichPresence(
                            new com.jagrosh.discordipc.entities.RichPresence.Builder().build() );
                }
                catch ( Exception ignored ) { /* best-effort */ }
                try { Thread.sleep( 500 ); }
                catch ( InterruptedException ie ) { Thread.currentThread().interrupt(); }

                discordRpcClient.close();
            }
            catch ( Exception e ) {
                Logger.logWarningSilent( LocalizationManager.get( "log.discordRpc.exitFailed" ) );
                Logger.logThrowable( e );
            }
            finally {
                discordRpcClient = null;
                // Reset cached party data so a subsequent init() (e.g. a launcher restart
                // without process exit) doesn't carry the previous session's join secret
                // into the new presence.
                clearJoinParty();
            }
        }
    }
}
