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


package com.micatechnologies.minecraft.launcher.gui;

import javafx.scene.web.WebView;
import net.hycrafthd.minecraft_authenticator.Constants;
import net.hycrafthd.minecraft_authenticator.microsoft.service.MicrosoftService;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The Microsoft sign-in page in an embedded {@link WebView}, shared by the full-screen login
 * screen and the "Add account" window: the sign-in URL, and the listener that catches the
 * OAuth redirect and hands back its authorization code or error.
 *
 * @since 2026.10
 */
final class MicrosoftSignIn
{
    /** Desktop browser user agent; Microsoft's sign-in pages degrade for unknown agents. */
    static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:147.0) Gecko/20100101 Firefox/147.0";

    /**
     * What the OAuth redirect carried.
     *
     * @param code  the authorization code, or {@code null} when the sign-in failed
     * @param error Microsoft's error description, or {@code null}
     *
     * @since 2026.10
     */
    record Callback( String code, String error )
    {
        /**
         * @return whether the user dismissed the sign-in rather than it failing
         *
         * @since 2026.10
         */
        boolean userCancelled()
        {
            return error != null && error.contains( "user has denied access" );
        }
    }

    private MicrosoftSignIn() { }

    /**
     * The sign-in URL. {@code prompt=select_account} forces Microsoft's account picker even
     * when the WebView still holds a live Microsoft session, which is what makes signing in
     * a second, different account possible at all: without it Microsoft silently signs the
     * cached account back in.
     *
     * @return the URL to load
     *
     * @since 2026.10
     */
    static String loginUrl()
    {
        return MicrosoftService.oAuthLoginUrl().toString() + "&prompt=select_account";
    }

    /**
     * Parses the query of the OAuth redirect URL. Pure, for testing. An {@code error}
     * parameter wins over a {@code code}; a redirect with neither is an unknown error.
     *
     * @param location the redirect URL the WebView landed on
     *
     * @return the code or the error
     *
     * @since 2026.10
     */
    static Callback parseCallback( String location )
    {
        String code = null;
        String error = null;
        boolean sawError = false;
        int q = location == null ? -1 : location.indexOf( '?' );
        if ( q >= 0 ) {
            String query = location.substring( q + 1 );
            int hash = query.indexOf( '#' );
            if ( hash >= 0 ) {
                query = query.substring( 0, hash );
            }
            for ( String pair : query.split( "&" ) ) {
                int eq = pair.indexOf( '=' );
                String name = URLDecoder.decode( eq < 0 ? pair : pair.substring( 0, eq ), StandardCharsets.UTF_8 );
                String value = eq < 0 ? "" : URLDecoder.decode( pair.substring( eq + 1 ), StandardCharsets.UTF_8 );
                switch ( name ) {
                    case "code" -> {
                        if ( code == null ) code = value;
                    }
                    case "error" -> sawError = true;
                    case "error_description" -> error = value;
                    default -> { /* state, session_state, ... */ }
                }
            }
        }
        if ( sawError || code == null || code.isEmpty() ) {
            return new Callback( null, error != null ? error : "" );
        }
        return new Callback( code, null );
    }

    /** Where Microsoft's sign-in sends the browser back with the result. */
    static final java.net.URI REDIRECT = java.net.URI.create( Constants.MICROSOFT_OAUTH_REDIRECT_URL );

    /**
     * The hosts the sign-in page may navigate to. Microsoft's account sign-in, sign-up,
     * verification and recovery pages live here; anything else is refused.
     */
    static final java.util.Set< String > SIGN_IN_HOSTS = java.util.Set.of(
            "login.live.com", "account.live.com", "signup.live.com", "login.microsoftonline.com",
            "login.microsoft.com", "account.microsoft.com" );

    /** Error text a refused navigation reports through the callback. */
    static final String NAVIGATION_REFUSED = "navigation_refused";

    /**
     * Reports whether the sign-in page may show this address: {@code about:blank}, or https on
     * one of {@link #SIGN_IN_HOSTS} with no user name in the address.
     *
     * @param location the address
     *
     * @return {@code true} when allowed
     *
     * @since 2026.12
     */
    static boolean isAllowedNavigation( String location )
    {
        if ( location == null || location.isEmpty() || "about:blank".equals( location ) ) {
            return true;
        }
        try {
            java.net.URI uri = new java.net.URI( location );
            String host = uri.getHost();
            return "https".equalsIgnoreCase( uri.getScheme() ) && uri.getRawUserInfo() == null && host != null
                    && SIGN_IN_HOSTS.contains( host.toLowerCase( java.util.Locale.ROOT ) )
                    && ( uri.getPort() == -1 || uri.getPort() == 443 );
        }
        catch ( java.net.URISyntaxException e ) {
            return false;
        }
    }

    /**
     * Reports whether an address is Microsoft's sign-in redirect: the same scheme, host and
     * path, compared exactly, not as a prefix.
     *
     * @param location the address
     *
     * @return {@code true} for the redirect
     *
     * @since 2026.12
     */
    static boolean isRedirect( String location )
    {
        if ( location == null ) {
            return false;
        }
        try {
            java.net.URI uri = new java.net.URI( location );
            return "https".equalsIgnoreCase( uri.getScheme() ) && uri.getRawUserInfo() == null
                    && REDIRECT.getHost().equalsIgnoreCase( uri.getHost() )
                    && ( uri.getPort() == -1 || uri.getPort() == 443 )
                    && REDIRECT.getPath().equals( uri.getPath() );
        }
        catch ( java.net.URISyntaxException e ) {
            return false;
        }
    }

    /**
     * The message shown to the user for a sign-in that ended in an error. Fixed text: the
     * error description in the redirect comes from the address and is not shown.
     *
     * @return the localized message
     *
     * @since 2026.12
     */
    static String errorForDisplay()
    {
        return com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager.get(
                "login.error.signInRefused" );
    }

    /**
     * Writes a sign-in error's description to the log only, cleaned and capped.
     *
     * @param callback the failed sign-in
     *
     * @since 2026.12
     */
    static void logErrorDetail( Callback callback )
    {
        String detail = callback == null || callback.error() == null ? "" : callback.error();
        com.micatechnologies.minecraft.launcher.files.Logger.logWarningSilent(
                com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager.format(
                        "log.login.msLoginErrorDetail",
                        com.micatechnologies.minecraft.launcher.utilities.UntrustedText.value( detail ) ) );
    }

    /**
     * Watches the WebView for the OAuth redirect and hands back its result once. The page may
     * only go to Microsoft's sign-in hosts over https: any other address is stopped, the page
     * is cleared, and the wait ends with an error. New windows are never opened.
     *
     * @param view       the sign-in WebView
     * @param waiting    set while a result is awaited; cleared when one is handed back
     * @param onCallback receives the result
     *
     * @since 2026.10
     */
    static void attach( WebView view, AtomicBoolean waiting, Consumer< Callback > onCallback )
    {
        javafx.scene.web.WebEngine engine = view.getEngine();
        // A page cannot open windows of its own, so nothing escapes the navigation check.
        engine.setCreatePopupHandler( features -> null );
        engine.locationProperty().addListener( ( obs, oldLocation, location ) -> {
            if ( isAllowedNavigation( location ) ) {
                return;
            }
            // JavaFX offers no veto before navigation, so the load is stopped as soon as the
            // address changes, before the page can run.
            engine.getLoadWorker().cancel();
            javafx.application.Platform.runLater( () -> engine.load( "about:blank" ) );
            com.micatechnologies.minecraft.launcher.files.Logger.logWarningSilent(
                    com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager.format(
                            "log.login.navigationRefused",
                            com.micatechnologies.minecraft.launcher.utilities.UntrustedText.value( location ) ) );
            if ( waiting.getAndSet( false ) ) {
                onCallback.accept( new Callback( null, NAVIGATION_REFUSED ) );
            }
        } );
        engine.getLoadWorker().stateProperty().addListener( ( obs, oldState, newState ) -> {
            if ( !waiting.get() ) {
                return;
            }
            // getLocation() is null before the first load and in some transitional states.
            String location = engine.getLocation();
            if ( !isRedirect( location ) ) {
                return;
            }
            waiting.set( false );
            engine.load( "about:blank" );
            onCallback.accept( parseCallback( location ) );
        } );
    }
}
