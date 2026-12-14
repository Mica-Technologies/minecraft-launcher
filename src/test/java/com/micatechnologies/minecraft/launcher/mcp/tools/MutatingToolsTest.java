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

package com.micatechnologies.minecraft.launcher.mcp.tools;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.mcp.approval.McpRiskClass;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the MCP tools that change state — install, create, fork, edit, uninstall, launch
 * and stop.
 *
 * <p>These are the first tools that can alter a user's machine, so the tests are weighted
 * towards the gates rather than the happy paths. Three properties carry most of the value.</p>
 *
 * <p><b>Risk classes must be right.</b> They are what decides whether a call prompts, and a
 * tool mislabelled {@code READ_ONLY} would run unattended under the auto-approve toggle. Every
 * tool here is asserted against its intended class.</p>
 *
 * <p><b>Content gates run before consent.</b> A hostile install URL, a traversing mod path, or
 * a request to delete a pack whose game is running must be refused by
 * {@code validateBeforeApproval} — which the dispatcher calls <em>ahead</em> of the approval
 * engine. Asking a user to approve something the launcher already knows is wrong is how a
 * consent dialog turns into noise.</p>
 *
 * <p><b>A refused call must not reach the action.</b> Asserted by the stub recording what it
 * was asked to do, rather than by inspecting the returned message.</p>
 */
class MutatingToolsTest
{
    private StubView view;
    private StubActions actions;
    private McpToolRegistry registry;

    /** Hand-rolled read-only view, per this repo's no-mocking-framework convention. */
    private static final class StubView implements McpLauncherView
    {
        private final List< PackSummary > packs = new ArrayList<>();
        private PackFootprint footprint;
        private LauncherStatus status = new LauncherStatus( "3.0-test", true, "Steve", 0 );

        @Override
        public List< PackSummary > packs() { return packs; }

        @Override
        public PackSummary pack( String friendlyName )
        {
            return packs.stream().filter( p -> p.friendlyName().equals( friendlyName ) )
                    .findFirst().orElse( null );
        }

        @Override
        public String manifestOf( String friendlyName ) { return null; }

        @Override
        public CrashInfo latestCrashOf( String friendlyName ) { return null; }

        @Override
        public PackFootprint footprintOf( String friendlyName ) { return footprint; }

        @Override
        public LauncherStatus status() { return status; }

        private final List< RunningGame > running = new ArrayList<>();

        @Override
        public List< RunningGame > runningGames() { return running; }

        private final java.util.Map< String, List< OptionalModInfo > > optional = new java.util.HashMap<>();

        @Override
        public List< OptionalModInfo > optionalModsOf( String friendlyName )
        {
            return pack( friendlyName ) == null ? null : optional.getOrDefault( friendlyName, List.of() );
        }
    }

    /** Hand-rolled actions that record what they were asked to do rather than doing it. */
    private static final class StubActions implements McpLauncherActions
    {
        private final List< String > performed = new ArrayList<>();
        private String blocked;
        private Outcome nextOutcome = Outcome.ok( "done" );

        @Override
        public Outcome installFromUrl( String url )
        {
            performed.add( "install:" + url );
            return nextOutcome;
        }

        @Override
        public Outcome uninstall( String friendlyName )
        {
            performed.add( "uninstall:" + friendlyName );
            return nextOutcome;
        }

        @Override
        public Outcome launch( String friendlyName, String account )
        {
            performed.add( "launch:" + friendlyName + ( account == null ? "" : ":" + account ) );
            return nextOutcome;
        }

        @Override
        public String whyLaunchBlocked( String friendlyName, String account ) { return blocked; }

        @Override
        public Outcome stopGame( String friendlyName )
        {
            performed.add( "stop:" + friendlyName );
            return nextOutcome;
        }

        @Override
        public Outcome createPack( String name, String modLoader, String modLoaderUrl )
        {
            performed.add( "create:" + name + ":" + modLoader + ":" + modLoaderUrl );
            return nextOutcome;
        }

        @Override
        public Outcome forkPack( String sourceFriendlyName, String newName )
        {
            performed.add( "fork:" + sourceFriendlyName + ":" + newName );
            return nextOutcome;
        }

        @Override
        public Outcome addMod( String friendlyName, String modName, String remoteUrl, String localPath, String sha1,
                               String sha256 )
        {
            performed.add( "addMod:" + friendlyName + ":" + localPath + ":" + sha1 + ":" + sha256 );
            return nextOutcome;
        }

        @Override
        public Outcome removeMod( String friendlyName, String identifier )
        {
            performed.add( "removeMod:" + friendlyName + ":" + identifier );
            return nextOutcome;
        }

        @Override
        public Outcome setOptionalMod( String friendlyName, String localName, boolean enabled )
        {
            performed.add( "setOptionalMod:" + friendlyName + ":" + localName + ":" + enabled );
            return nextOutcome;
        }
    }

    @BeforeEach
    void setUp()
    {
        view = new StubView();
        actions = new StubActions();
        registry = new McpToolRegistry();
        MutatingTools.registerAll( registry, view, actions );
        view.packs.add( new McpLauncherView.PackSummary( "Installed Pack", "1.0", "1.0", false, "forge", true, false ) );
        view.packs.add( new McpLauncherView.PackSummary( "Not Installed", "1.0", "1.0", false, "forge", false, false ) );
    }

    // region registration and risk classes

    @Test
    void everyToolHasALocalizedTitleAndDescription()
    {
        // The consent dialog and the Settings list show these; a tool without them would fall
        // back to English in every language.
        assertFalse( registry.all().isEmpty() );
        for ( McpTool tool : registry.all() ) {
            assertNotNull( LocalizationManager.getOr( "mcp.tool." + tool.name() + ".title", null ),
                           tool.name() + " has no localized title" );
            assertNotNull( LocalizationManager.getOr( "mcp.tool." + tool.name() + ".description", null ),
                           tool.name() + " has no localized description" );
        }
    }

    @Test
    void everyMutatingToolRegisters()
    {
        assertEquals( MutatingTools.toolNames().size(), registry.size() );
        for ( String name : MutatingTools.toolNames() ) {
            assertNotNull( registry.find( name ), name + " should be registered" );
        }
    }

    /**
     * The classification that decides whether a call prompts. A tool mislabelled
     * {@code READ_ONLY} would run unattended under the auto-approve toggle, so each of these
     * is pinned deliberately rather than inferred.
     */
    @Test
    void eachToolCarriesItsIntendedRiskClass()
    {
        assertEquals( McpRiskClass.MUTATING, registry.find( "install_modpack" ).riskClass() );
        assertEquals( McpRiskClass.MUTATING, registry.find( "create_modpack" ).riskClass() );
        assertEquals( McpRiskClass.MUTATING, registry.find( "fork_modpack" ).riskClass() );
        assertEquals( McpRiskClass.MUTATING, registry.find( "add_mod_to_modpack" ).riskClass() );
        assertEquals( McpRiskClass.MUTATING, registry.find( "remove_mod_from_modpack" ).riskClass() );
        assertEquals( McpRiskClass.MUTATING, registry.find( "set_optional_mod" ).riskClass(),
                      "same class as add_mod_to_modpack: it decides which jars the next sync installs" );
        assertEquals( McpRiskClass.DESTRUCTIVE, registry.find( "uninstall_modpack" ).riskClass() );
        assertEquals( McpRiskClass.EXECUTE, registry.find( "launch_modpack" ).riskClass() );
        assertEquals( McpRiskClass.EXECUTE, registry.find( "stop_game" ).riskClass() );
    }

    /** None of these may ever be read-only — that is the whole reason they are gated. */
    @Test
    void noMutatingToolIsMarkedReadOnly()
    {
        for ( McpTool tool : registry.all() ) {
            assertTrue( tool.riskClass().mutatesState(), tool.name() + " must not be read-only" );
        }
    }

    @Test
    void everyToolDescribesWhatItChanges()
    {
        for ( McpTool tool : registry.all() ) {
            assertTrue( tool.description().length() > 40, tool.name() + " needs a real description" );
            assertEquals( "object", tool.inputSchema().get( "type" ).getAsString() );
        }
    }

    @Test
    void registrationRequiresEveryCollaborator()
    {
        assertThrows( IllegalArgumentException.class,
                      () -> MutatingTools.registerAll( null, view, actions ) );
        assertThrows( IllegalArgumentException.class,
                      () -> MutatingTools.registerAll( new McpToolRegistry(), null, actions ) );
        assertThrows( IllegalArgumentException.class,
                      () -> MutatingTools.registerAll( new McpToolRegistry(), view, null ) );
    }

    // endregion

    // region install_modpack — the install-source gate

    @Test
    void aWellFormedHttpsUrlPassesTheGateAndInstalls()
    {
        assertNull( validate( "install_modpack", args( "url", "https://example.test/pack.json" ) ) );
        invoke( "install_modpack", args( "url", "https://example.test/pack.json" ) );
        assertEquals( List.of( "install:https://example.test/pack.json" ), actions.performed );
    }

    /**
     * The gate that matters: a URL the launcher already refuses must never become a consent
     * prompt. These are the shapes {@code classifyInstallUrl} rejects outright.
     */
    @Test
    void aRefusedInstallUrlIsRejectedBeforeTheUserIsAsked()
    {
        for ( String hostile : new String[]{ "http://example.test/pack.json",
                                             "file:///etc/passwd",
                                             "ftp://example.test/pack.json",
                                             "not a url",
                                             "" } ) {
            assertNotNull( validate( "install_modpack", args( "url", hostile ) ),
                           "should have been refused: " + hostile );
        }
        assertTrue( actions.performed.isEmpty(), "nothing may be installed: " + actions.performed );
    }

    /**
     * An untrusted-but-well-formed host is exactly what the consent dialog is for, so it must
     * NOT be rejected here — refusing it would make the tool useless for any pack not on the
     * allowlist.
     */
    @Test
    void anUntrustedButWellFormedHostReachesTheConsentGate()
    {
        assertNull( validate( "install_modpack",
                              args( "url", "https://some-random-host.test/pack.json" ) ),
                    "an unknown https host should be asked about, not refused outright" );
    }

    // endregion

    // region add_mod_to_modpack — URL and path containment

    @Test
    void aValidModAdditionPasses()
    {
        assertNull( validate( "add_mod_to_modpack", modArgs( "jei.jar" ) ) );
    }

    /**
     * Issue 101: a mod's local path is resolved against the mods folder, so following the old
     * description ("mods/jei.jar") put the jar in mods/mods/, where the game never loads it.
     */
    @Test
    void aLeadingModsFolderIsDroppedBeforeTheActionRuns()
    {
        for ( String given : new String[]{ "mods/jei.jar", "MODS\\jei.jar", "./mods/jei.jar", " jei.jar " } ) {
            actions.performed.clear();
            assertNull( validate( "add_mod_to_modpack", modArgs( given ) ), given );
            invoke( "add_mod_to_modpack", modArgs( given ) );
            assertEquals( List.of( "addMod:Installed Pack:jei.jar:null:null" ), actions.performed, given );
        }
    }

    @Test
    void aModPathWithAnyOtherFolderIsRefused()
    {
        for ( String nested : new String[]{ "mods/mods/jei.jar", "sub/jei.jar", "mods/1.12.2/jei.jar",
                                            "config/jei.jar" } ) {
            String refusal = validate( "add_mod_to_modpack", modArgs( nested ) );
            assertNotNull( refusal, nested );
            assertTrue( refusal.contains( "mods/" ), "says where it would have landed: " + refusal );
        }
        assertNotNull( validate( "add_mod_to_modpack", modArgs( "mods/" ) ), "no file name left" );
        assertTrue( actions.performed.isEmpty() );
    }

    @Test
    void optionalHashesAreCheckedForShapeAndPassedLowerCase()
    {
        JsonObject arguments = modArgs( "jei.jar" );
        arguments.addProperty( "sha1", "A".repeat( 40 ) );
        arguments.addProperty( "sha256", "B".repeat( 64 ) );
        assertNull( validate( "add_mod_to_modpack", arguments ) );
        invoke( "add_mod_to_modpack", arguments );
        assertEquals( List.of( "addMod:Installed Pack:jei.jar:" + "a".repeat( 40 ) + ":" + "b".repeat( 64 ) ),
                      actions.performed );

        for ( String[] bad : new String[][]{ { "sha1", "abc" }, { "sha1", "z".repeat( 40 ) },
                                             { "sha256", "a".repeat( 40 ) } } ) {
            JsonObject wrong = modArgs( "jei.jar" );
            wrong.addProperty( bad[ 0 ], bad[ 1 ] );
            assertNotNull( validate( "add_mod_to_modpack", wrong ), bad[ 0 ] + "=" + bad[ 1 ] );
        }
    }

    @Test
    void theSchemaKeepsTheHashesOptional()
    {
        JsonObject schema = registry.find( "add_mod_to_modpack" ).inputSchema();
        assertTrue( schema.getAsJsonObject( "properties" ).has( "sha256" ) );
        assertFalse( schema.getAsJsonArray( "required" ).toString().contains( "sha" ) );
        assertFalse( schema.getAsJsonObject( "properties" ).getAsJsonObject( "localPath" ).get( "description" )
                           .getAsString().contains( "mods/jei.jar" ), "the description no longer teaches mods/x.jar" );
    }

    @Test
    void aModUrlFacesTheSameInstallSourceGate()
    {
        JsonObject arguments = modArgs( "jei.jar" );
        arguments.addProperty( "remoteUrl", "http://example.test/jei.jar" );
        assertNotNull( validate( "add_mod_to_modpack", arguments ) );
    }

    /**
     * The path is joined to the pack root before anything is downloaded to it, so this is the
     * same containment question as the archive extractors — and it is answered before consent,
     * because a traversal attempt is not something to ask the user to adjudicate.
     */
    @Test
    void aTraversingModPathIsRefusedBeforeTheUserIsAsked()
    {
        for ( String hostile : new String[]{ "../outside.jar", "mods/../../outside.jar",
                                             "/etc/passwd", "\\\\windows\\\\system32",
                                             "C:\\\\evil.jar", "mods/..\\\\..\\\\out.jar" } ) {
            assertNotNull( validate( "add_mod_to_modpack", modArgs( hostile ) ),
                           "should have been refused: " + hostile );
        }
        assertTrue( actions.performed.isEmpty() );
    }

    @Test
    void aModPathWithControlCharactersIsRefused()
    {
        assertNotNull( MutatingTools.rejectUnsafeLocalPath( "mods/evil\u0000.jar" ) );
        assertNotNull( MutatingTools.rejectUnsafeLocalPath( "mods/evil\nname.jar" ) );
    }

    /** A dot inside a filename is fine — only the traversal segment is refused. */
    @Test
    void ordinaryModPathsAreAccepted()
    {
        for ( String fine : new String[]{ "mods/jei.jar", "mods/sub/dir/mod.jar",
                                          "mods/mod.1.2.3.jar", "mods/.hidden.jar" } ) {
            assertNull( MutatingTools.rejectUnsafeLocalPath( fine ), fine );
        }
    }

    @Test
    void addingToAnUnknownPackIsRefused()
    {
        JsonObject arguments = modArgs( "jei.jar" );
        arguments.addProperty( "friendlyName", "Ghost Pack" );
        assertNotNull( validate( "add_mod_to_modpack", arguments ) );
    }

    // endregion

    // region create and fork — name collisions

    @Test
    void creatingAPackThatAlreadyExistsIsRefused()
    {
        assertNotNull( validate( "create_modpack", args( "name", "Installed Pack" ) ) );
        assertNull( validate( "create_modpack", args( "name", "Brand New" ) ) );
    }

    /**
     * The manifest file is named from the letters and digits of the name, lower-cased, so a
     * name differing only in case, spacing or punctuation would overwrite another pack's
     * manifest. It is refused before the user is asked.
     */
    @Test
    void aNameThatSanitizesLikeAnExistingPackIsRefused()
    {
        for ( String nearDuplicate : new String[]{ "installed pack", "Installed-Pack", "INSTALLEDPACK",
                                                   "installed_pack!", "not installed" } ) {
            assertNotNull( validate( "create_modpack", args( "name", nearDuplicate ) ), nearDuplicate );

            JsonObject fork = new JsonObject();
            fork.addProperty( "friendlyName", "Installed Pack" );
            fork.addProperty( "newName", nearDuplicate );
            assertNotNull( validate( "fork_modpack", fork ), nearDuplicate );
        }
    }

    /**
     * The loader installer is downloaded and run, so its URL is held to the same install-source
     * rules as install_modpack's and add_mod_to_modpack's.
     */
    @Test
    void aModLoaderUrlTheLauncherRefusesIsRejectedBeforeApproval()
    {
        for ( String refused : new String[]{ "http://example.com/forge-installer.jar",
                                             "file:///C:/Windows/System32/evil.jar",
                                             "ftp://example.com/forge.jar", "not a url",
                                             "https://example.com/a\nb.jar" } ) {
            JsonObject arguments = args( "name", "Brand New" );
            arguments.addProperty( "modLoaderUrl", refused );
            assertNotNull( validate( "create_modpack", arguments ), refused );
        }

        JsonObject https = args( "name", "Brand New" );
        https.addProperty( "modLoaderUrl", "https://maven.minecraftforge.net/forge-installer.jar" );
        assertNull( validate( "create_modpack", https ) );
    }

    @Test
    void aNameWithNoLettersOrDigitsIsRefused()
    {
        assertNotNull( validate( "create_modpack", args( "name", "!!! ---" ) ) );
    }

    @Test
    void optionalCreateArgumentsAreForwardedAsNullWhenAbsent()
    {
        invoke( "create_modpack", args( "name", "Brand New" ) );
        assertEquals( List.of( "create:Brand New:null:null" ), actions.performed );
    }

    @Test
    void forkingRequiresAnExistingSourceAndAFreeName()
    {
        JsonObject good = new JsonObject();
        good.addProperty( "friendlyName", "Installed Pack" );
        good.addProperty( "newName", "My Fork" );
        assertNull( validate( "fork_modpack", good ) );

        JsonObject unknownSource = new JsonObject();
        unknownSource.addProperty( "friendlyName", "Ghost" );
        unknownSource.addProperty( "newName", "My Fork" );
        assertNotNull( validate( "fork_modpack", unknownSource ) );

        JsonObject takenName = new JsonObject();
        takenName.addProperty( "friendlyName", "Installed Pack" );
        takenName.addProperty( "newName", "Not Installed" );
        assertNotNull( validate( "fork_modpack", takenName ) );
    }

    // endregion

    // region uninstall — the destructive gate

    @Test
    void uninstallingAnExistingPackPasses()
    {
        assertNull( validate( "uninstall_modpack", args( "friendlyName", "Installed Pack" ) ) );
    }

    /**
     * Deleting files out from under a live game corrupts whatever it writes next, and the user
     * would blame the game rather than a tool call they approved minutes earlier.
     */
    @Test
    void uninstallingAPackWhileItsGameIsRunningIsRefused()
    {
        view.running.add( new McpLauncherView.RunningGame( "Installed Pack", "Steve", "running", 60 ) );
        assertNotNull( validate( "uninstall_modpack", args( "friendlyName", "Installed Pack" ) ) );
        assertTrue( actions.performed.isEmpty() );
    }

    /** Only the running pack is protected; another game running elsewhere doesn't matter. */
    @Test
    void uninstallingAPackWhileAnotherGameRunsPasses()
    {
        view.running.add( new McpLauncherView.RunningGame( "Other Pack", "Steve", "running", 60 ) );
        assertNull( validate( "uninstall_modpack", args( "friendlyName", "Installed Pack" ) ) );
    }

    @Test
    void uninstallingAnUnknownPackIsRefused()
    {
        assertNotNull( validate( "uninstall_modpack", args( "friendlyName", "Ghost" ) ) );
    }

    // endregion

    // region what the destructive prompt tells the user

    /**
     * Plan section 5.4: a destructive prompt must say what would be <b>lost</b>, not only what
     * would be run. "Delete All the Mods 9?" and "Delete All the Mods 9 — 4.2 GB, 3 worlds?"
     * are different questions, and only the second one can be answered responsibly.
     */
    @Test
    void theUninstallPromptNamesTheSizeAndWorldsAtStake()
    {
        view.footprint = new McpLauncherView.PackFootprint( 4_509_715_660L, 3, false );
        String detail = registry.find( "uninstall_modpack" )
                .consentDetail( args( "friendlyName", "Installed Pack" ) );

        assertNotNull( detail );
        assertTrue( detail.contains( "4.2 GB" ), detail );
        assertTrue( detail.contains( "3 saved worlds" ), detail );
        assertTrue( detail.contains( "cannot be undone" ), detail );
    }

    /** Worlds are the unrecoverable part, so a pack with none must not imply otherwise. */
    @Test
    void aPackWithNoWorldsDoesNotClaimAny()
    {
        view.footprint = new McpLauncherView.PackFootprint( 1_048_576L, 0, false );
        String detail = registry.find( "uninstall_modpack" )
                .consentDetail( args( "friendlyName", "Installed Pack" ) );
        assertFalse( detail.contains( "world" ), detail );
    }

    @Test
    void oneWorldIsDescribedInTheSingular()
    {
        view.footprint = new McpLauncherView.PackFootprint( 1_048_576L, 1, false );
        assertTrue( registry.find( "uninstall_modpack" )
                            .consentDetail( args( "friendlyName", "Installed Pack" ) )
                            .contains( "1 saved world." ) );
    }

    /**
     * A truncated measurement must say "at least" rather than quietly under-reporting. A user
     * told "1 GB" about a 40 GB pack was misinformed by the prompt meant to inform them.
     */
    @Test
    void aTruncatedMeasurementIsReportedAsALowerBound()
    {
        view.footprint = new McpLauncherView.PackFootprint( 1_073_741_824L, 2, true );
        assertTrue( registry.find( "uninstall_modpack" )
                            .consentDetail( args( "friendlyName", "Installed Pack" ) )
                            .contains( "at least" ) );
    }

    /** A measurement that failed still yields a prompt, just a less specific one. */
    @Test
    void anUnmeasurablePackStillGetsAWarning()
    {
        view.footprint = null;
        String detail = registry.find( "uninstall_modpack" )
                .consentDetail( args( "friendlyName", "Installed Pack" ) );
        assertNotNull( detail );
        assertTrue( detail.contains( "permanently deletes" ), detail );
    }

    /** Only the destructive tool volunteers extra detail; the rest have nothing to add. */
    @Test
    void nonDestructiveToolsAddNoConsentDetail()
    {
        for ( McpTool tool : registry.all() ) {
            if ( tool.name().equals( "uninstall_modpack" ) ) {
                continue;
            }
            assertNull( tool.consentDetail( args( "friendlyName", "Installed Pack" ) ),
                        tool.name() + " should not add consent detail" );
        }
    }

    @Test
    void sizesAreRenderedTheWayAPersonReadsThem()
    {
        assertEquals( "512 bytes", MutatingTools.describeSize( 512L ) );
        assertEquals( "1.0 KB", MutatingTools.describeSize( 1024L ) );
        assertEquals( "1.0 MB", MutatingTools.describeSize( 1024L * 1024 ) );
        assertEquals( "4.2 GB", MutatingTools.describeSize( 4_509_715_660L ) );
        assertEquals( "512 MB", MutatingTools.describeSize( 512L * 1024 * 1024 ) );
        assertEquals( "0 bytes", MutatingTools.describeSize( 0L ) );
    }

    // endregion

    // region launch and stop

    @Test
    void launchingAnInstalledPackWhileSignedInPasses()
    {
        assertNull( validate( "launch_modpack", args( "friendlyName", "Installed Pack" ) ) );
    }

    @Test
    void launchingAPackThatIsNotInstalledIsRefused()
    {
        assertNotNull( validate( "launch_modpack", args( "friendlyName", "Not Installed" ) ) );
    }

    /** Launching without an account would fail deep in the launch pipeline; refuse early. */
    @Test
    void launchingWhileSignedOutIsRefused()
    {
        view.status = new McpLauncherView.LauncherStatus( "3.0-test", false, "", 1 );
        assertNotNull( validate( "launch_modpack", args( "friendlyName", "Installed Pack" ) ) );
    }

    /** A second game is fine; what the launcher says blocks it (same pack, busy account) is shown. */
    @Test
    void aBlockedLaunchIsRefusedWithTheLaunchersReason()
    {
        view.running.add( new McpLauncherView.RunningGame( "Other Pack", "Steve", "running", 60 ) );
        assertNull( validate( "launch_modpack", args( "friendlyName", "Installed Pack" ) ) );

        actions.blocked = "That account is already playing \"Other Pack\".";
        assertEquals( actions.blocked, validate( "launch_modpack", args( "friendlyName", "Installed Pack" ) ) );
        assertTrue( actions.performed.isEmpty() );
    }

    @Test
    void aNamedAccountIsPassedThrough()
    {
        JsonObject arguments = args( "friendlyName", "Installed Pack" );
        arguments.addProperty( "account", "Alex" );
        invoke( "launch_modpack", arguments );
        assertEquals( List.of( "launch:Installed Pack:Alex" ), actions.performed );
    }

    @Test
    void stoppingIsRefusedWhenNothingIsRunning()
    {
        assertNotNull( validate( "stop_game", new JsonObject() ) );
    }

    @Test
    void theOnlyRunningGameCanBeStoppedWithoutNamingIt()
    {
        view.running.add( new McpLauncherView.RunningGame( "Installed Pack", "Steve", "running", 60 ) );
        assertNull( validate( "stop_game", new JsonObject() ) );
        invoke( "stop_game", new JsonObject() );
        assertEquals( List.of( "stop:Installed Pack" ), actions.performed );
    }

    @Test
    void withSeveralGamesRunningTheOneToStopMustBeNamed()
    {
        view.running.add( new McpLauncherView.RunningGame( "Pack A", "Alex", "running", 60 ) );
        view.running.add( new McpLauncherView.RunningGame( "Pack B", "Blake", "preparing", 0 ) );
        String problem = validate( "stop_game", new JsonObject() );
        assertNotNull( problem );
        assertTrue( problem.contains( "Pack A" ) && problem.contains( "Pack B" ), problem );

        assertNull( validate( "stop_game", args( "friendlyName", "pack b" ) ), "names match case-insensitively" );
        invoke( "stop_game", args( "friendlyName", "Pack B" ) );
        assertEquals( List.of( "stop:Pack B" ), actions.performed );
    }

    @Test
    void stoppingAPackThatIsNotRunningIsRefused()
    {
        view.running.add( new McpLauncherView.RunningGame( "Pack A", "Alex", "running", 60 ) );
        assertNotNull( validate( "stop_game", args( "friendlyName", "Pack Z" ) ) );
    }

    // endregion

    // region outcome mapping

    @Test
    void aFailedActionBecomesAToolError()
    {
        actions.nextOutcome = McpLauncherActions.Outcome.failed( "the download timed out" );
        McpToolResult result = invoke( "install_modpack", args( "url", "https://example.test/p.json" ) );
        assertTrue( result.isError() );
        assertEquals( "the download timed out", result.rawTextBlocks().get( 0 ) );
    }

    @Test
    void aSuccessfulActionBecomesAToolSuccess()
    {
        actions.nextOutcome = McpLauncherActions.Outcome.ok( "installed Foo" );
        McpToolResult result = invoke( "install_modpack", args( "url", "https://example.test/p.json" ) );
        assertFalse( result.isError() );
        assertEquals( "installed Foo", result.rawTextBlocks().get( 0 ) );
    }

    /** An implementation returning nothing must not be read as success. */
    @Test
    void anAbsentOutcomeBecomesAnError()
    {
        actions.nextOutcome = null;
        assertTrue( invoke( "install_modpack", args( "url", "https://example.test/p.json" ) ).isError() );
    }

    // endregion

    // region set_optional_mod

    private void givePackOptionalMods()
    {
        view.optional.put( "Installed Pack", List.of(
                new McpLauncherView.OptionalModInfo( "ausm.jar", "AUSM", "Shaders", false, false, null, true, false,
                                                     List.of(), List.of() ),
                new McpLauncherView.OptionalModInfo( "Lib.jar", "Lib", "", true, true, null, true, true,
                                                     List.of(), List.of() ) ) );
    }

    private static JsonObject optionalArgs( String pack, String mod, Object enabled )
    {
        JsonObject arguments = new JsonObject();
        arguments.addProperty( "friendlyName", pack );
        arguments.addProperty( "mod", mod );
        if ( enabled instanceof Boolean b ) {
            arguments.addProperty( "enabled", b );
        }
        else if ( enabled != null ) {
            arguments.addProperty( "enabled", enabled.toString() );
        }
        return arguments;
    }

    @Test
    void setOptionalModAcceptsAKnownModInAnySpelling()
    {
        givePackOptionalMods();
        assertNull( validate( "set_optional_mod", optionalArgs( "Installed Pack", "ausm.jar", true ) ) );
        assertNull( validate( "set_optional_mod", optionalArgs( "Installed Pack", "mods/AUSM.jar", false ) ) );
        assertNull( validate( "set_optional_mod", optionalArgs( "Installed Pack", "lib.jar", "false" ) ) );
    }

    @Test
    void setOptionalModRefusesBeforeConsent()
    {
        givePackOptionalMods();
        assertNotNull( validate( "set_optional_mod", optionalArgs( "Nope", "ausm.jar", true ) ), "unknown pack" );
        assertNotNull( validate( "set_optional_mod", optionalArgs( "Installed Pack", "", true ) ), "no mod" );
        assertNotNull( validate( "set_optional_mod", optionalArgs( "Installed Pack", "ausm.jar", null ) ),
                       "no enabled" );
        assertNotNull( validate( "set_optional_mod", optionalArgs( "Installed Pack", "ausm.jar", "maybe" ) ),
                       "enabled not a boolean" );
        String unknownMod = validate( "set_optional_mod", optionalArgs( "Installed Pack", "ghost.jar", true ) );
        assertNotNull( unknownMod );
        assertTrue( unknownMod.contains( "ausm.jar" ), "the refusal lists the real names: " + unknownMod );
        assertNotNull( validate( "set_optional_mod", optionalArgs( "Not Installed", "ausm.jar", true ) ),
                       "a pack without optional mods" );
    }

    @Test
    void setOptionalModPassesTheNormalisedNameToTheAction()
    {
        givePackOptionalMods();
        assertFalse( invoke( "set_optional_mod", optionalArgs( "Installed Pack", "mods/AUSM.jar", true ) ).isError() );
        assertEquals( List.of( "setOptionalMod:Installed Pack:AUSM.jar:true" ), actions.performed );
    }

    // endregion

    // region helpers

    private String validate( String toolName, JsonObject arguments )
    {
        return registry.find( toolName ).validateBeforeApproval( arguments );
    }

    private McpToolResult invoke( String toolName, JsonObject arguments )
    {
        try {
            return registry.find( toolName )
                    .invoke( new McpCallContext( "Test Client", "session-1" ), arguments );
        }
        catch ( Exception e ) {
            throw new AssertionError( "tool threw instead of returning a result", e );
        }
    }

    private static JsonObject args( String key, String value )
    {
        JsonObject arguments = new JsonObject();
        arguments.addProperty( key, value );
        return arguments;
    }

    private static JsonObject modArgs( String localPath )
    {
        JsonObject arguments = new JsonObject();
        arguments.addProperty( "friendlyName", "Installed Pack" );
        arguments.addProperty( "modName", "JEI" );
        arguments.addProperty( "remoteUrl", "https://example.test/jei.jar" );
        arguments.addProperty( "localPath", localPath );
        return arguments;
    }

    // endregion

    @Test
    void installLaunchStopAndUninstallAreAskedAboutOnEveryCall()
    {
        for ( String name : List.of( "install_modpack", "launch_modpack", "stop_game", "uninstall_modpack" ) ) {
            assertFalse( registry.find( name ).offersSessionGrant(), name );
        }
        for ( String name : List.of( "create_modpack", "fork_modpack", "add_mod_to_modpack",
                                     "remove_mod_from_modpack", "set_optional_mod" ) ) {
            assertTrue( registry.find( name ).offersSessionGrant(), name );
        }
    }
}
