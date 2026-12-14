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

package com.micatechnologies.minecraft.launcher.gui;

import com.micatechnologies.minecraft.launcher.LauncherCore;
import com.micatechnologies.minecraft.launcher.game.auth.MCLauncherAuthManager;
import com.micatechnologies.minecraft.launcher.config.ConfigManager;
import com.micatechnologies.minecraft.launcher.consts.ConfigConstants;
import com.micatechnologies.minecraft.launcher.consts.LauncherConstants;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.exceptions.ModpackException;
import com.micatechnologies.minecraft.launcher.files.LocalPathManager;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.files.RuntimeManager;
import com.micatechnologies.minecraft.launcher.files.SynchronizedFileManager;
import com.micatechnologies.minecraft.launcher.utilities.AnnouncementManager;
import com.micatechnologies.minecraft.launcher.utilities.DiscordRpcUtility;
import com.micatechnologies.minecraft.launcher.utilities.NetworkUtilities;
import com.micatechnologies.minecraft.launcher.utilities.SystemUtilities;
import io.github.palexdev.materialfx.controls.MFXButton;
import io.github.palexdev.materialfx.controls.MFXComboBox;
import io.github.palexdev.materialfx.controls.MFXProgressBar;
import io.github.palexdev.materialfx.controls.MFXToggleButton;
import javafx.collections.ObservableList;
import javafx.fxml.FXML;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.Spinner;
import javafx.scene.control.SpinnerValueFactory;
import javafx.scene.layout.RowConstraints;
import javafx.scene.layout.StackPane;
import javafx.stage.DirectoryChooser;
import javafx.stage.Stage;
import me.cortex.jarscanner.Constants;
import me.cortex.jarscanner.Main;
import me.cortex.jarscanner.Progress;
import me.cortex.jarscanner.Results;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.math3.util.Precision;
import oshi.SystemInfo;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * JavaFX controller backing the launcher's Settings screen ({@code gui/settingsGUI.fxml}).
 *
 * <p>The screen is organized as a left-hand category sidebar (Account, Game, Appearance, Advanced,
 * Network, Security, System, Discord, RGB, About) plus a {@link StackPane} of stacked content panes;
 * {@link #showCategory(int)} swaps which pane is visible. {@link #setup()} binds every control to its
 * backing {@link ConfigManager} key, with the heavier per-tab wiring delegated to
 * {@link #setupAccountTab()}, {@link #setupAboutTab()}, and {@link #setupRgbTab()}.</p>
 *
 * <p>Two save styles share a single {@link #persistSettings()} body: the plain Save button and the
 * Save &amp; Restart shortcut (the latter shown only while a pending language change needs a full
 * relaunch to take effect). Navigating away — return button, window close, or an {@code mmcl://}
 * deep-link — is guarded against discarding unsaved edits via {@link #hasUnsavedChanges()} and the
 * paired confirmation prompts.</p>
 *
 * <p>Some controls (the Advanced-tab backup policy, RGB toggles, and a few others) persist
 * immediately through change listeners rather than waiting for Save; those are intentionally
 * excluded from the unsaved-changes comparison.</p>
 *
 * @see MCLauncherAbstractGui
 * @see ConfigManager
 */
public class MCLauncherSettingsGui extends MCLauncherAbstractGui
{
    /**
     * Listener installed on the min-RAM spinner that raises the max-RAM spinner's lower bound so the
     * two RAM controls can never cross. Retained as a field so {@link #cleanup()} can detach it.
     */
    private javafx.beans.value.ChangeListener< Double > minRamListener;

    /**
     * Listener installed on the max-RAM spinner that lowers the min-RAM spinner's upper bound so the
     * two RAM controls can never cross. Retained as a field so {@link #cleanup()} can detach it.
     */
    private javafx.beans.value.ChangeListener< Double > maxRamListener;

    /** Game tab: minimum JVM heap in whole/fractional gigabytes. Persisted via
     *  {@link ConfigManager#setMinRam} (converted to MB). Clamped against {@link #maxRamGb}. */
    @SuppressWarnings( "unused" )
    @FXML
    Spinner< Double > minRamGb;

    /** Game tab: maximum JVM heap in whole/fractional gigabytes. Persisted via
     *  {@link ConfigManager#setMaxRam} (converted to MB). Clamped against {@link #minRamGb}. */
    @SuppressWarnings( "unused" )
    @FXML
    Spinner< Double > maxRamGb;

    /** Game tab: enables verbose debug logging. Forced off and disabled in dev builds. Backed by
     *  {@link ConfigManager#getDebugLogging}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton debugCheckBox;

    /** Appearance tab: allows launcher windows to be resized. Backed by
     *  {@link ConfigManager#getResizableWindows}; applied to the stage on save. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton windowResizeCheckBox;

    /** Discord tab: enables Discord rich-presence. Backed by {@link ConfigManager#getDiscordRpcEnable};
     *  disabling it on save tears down the live RPC client. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton discordCheckBox;

    /** Discord tab: enables surfacing Discord server invites. Backed by
     *  {@link ConfigManager#getDiscordInvitesEnable}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton discordInvitesCheckBox;

    /** Advanced tab: enables enhanced (extra-detail) logging. Backed by
     *  {@link ConfigManager#getEnhancedLogging}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton enhancedLoggingCheckBox;

    /** Game tab: shows the in-launcher game console while a modpack runs. Backed by
     *  {@link ConfigManager#getInGameConsoleEnable}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton inGameConsoleCheckBox;

    /** Game tab: in-game console scrollback cap. Items are localized labels (including an
     *  "Unlimited" entry for {@code 0}); the selected index maps to a preset in
     *  {@link ConfigConstants#CONSOLE_LOG_MAX_LINES_PRESETS}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXComboBox< String > consoleLogMaxLinesSelection;

    /** System tab: throttles background work while the machine is on battery. Backed by
     *  {@link ConfigManager#getBatteryThrottleEnable}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton batteryThrottleCheckBox;

    /** Advanced tab: enables the LWJGL ARM64 native-library patch. Backed by
     *  {@link ConfigManager#getLwjglArmPatchEnable}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton lwjglArmPatchCheckBox;

    /** Security tab: opens a directory chooser to pick the folder the security scan targets;
     *  updates {@link #scanFolder} and {@link #scanFolderLabel}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton scanFolderBtn;

    /** Security tab: starts the jarscanner security scan of {@link #scanFolder}, or cancels an
     *  in-progress scan when {@link #scanning} is set. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton scanBtn;

    /** Advanced tab: wipes the entire launcher data directory and restarts (confirmed first). */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton resetLauncherBtn;

    /** Advanced tab: clears every installed Java runtime so they are re-downloaded on demand
     *  (confirmed first). */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton resetRuntimeBtn;

    /** Advanced tab: navigates to the runtime-management screen. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton manageRuntimeBtn;

    /** Network tab: enables routing launcher traffic through a proxy. Backed by
     *  {@link ConfigManager#getProxyEnable}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton proxyEnableCheckBox;

    /** Network tab: proxy hostname/IP. Backed by {@link ConfigManager#getProxyHost}. */
    @SuppressWarnings( "unused" )
    @FXML
    javafx.scene.control.TextField proxyHostField;

    /** Network tab: proxy port (1–65535). Backed by {@link ConfigManager#getProxyPort}. */
    @SuppressWarnings( "unused" )
    @FXML
    Spinner< Integer > proxyPortSpinner;

    /** Network tab: proxy type. Items come from {@link ConfigConstants#PROXY_TYPES}; backed by
     *  {@link ConfigManager#getProxyType}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXComboBox< String > proxyTypeSelection;

    /** Advanced tab: writes the full launcher config to a user-chosen JSON file via
     *  {@link ConfigManager#exportConfig}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton exportSettingsBtn;

    /** Advanced tab: loads launcher config from a user-chosen JSON file via
     *  {@link ConfigManager#importConfig}, then reloads the Settings screen. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton importSettingsBtn;

    /** Advanced tab: opens the launcher's local data directory in the OS file browser. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton openFolderBtn;

    /** Persists every settings control to config (see {@link #persistSettings()}) and briefly
     *  flashes a "Saved" label. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton saveBtn;

    /** Save shortcut that also relaunches the launcher. Hidden in FXML; shown
     *  only while the language dropdown differs from the saved override, because
     *  a language change needs a relaunch to fully re-apply. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton saveAndRestartBtn;

    /** Navbar button that returns to the main menu, prompting first if there are unsaved changes. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton returnBtn;

    /** About/System tab: shows the launcher version (or a dev-mode sentinel in dev builds). */
    @SuppressWarnings( "unused" )
    @FXML
    Label versionLabel;

    /** System tab: shows total / used system RAM, populated off the FX thread because the OSHI
     *  hardware query can stall. */
    @SuppressWarnings( "unused" )
    @FXML
    Label sysRamLabel;

    /** Appearance tab: UI theme selection. Items come from {@link ConfigConstants#ALLOWED_THEMES};
     *  backed by {@link ConfigManager#getTheme}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXComboBox< String > themeSelection;

    /** Appearance tab: UI language selection. The first item is the "Use OS Language" sentinel that
     *  clears the override; the rest map to BCP-47 tags via
     *  {@code SupportedLocales}. Backed by {@link ConfigManager#getLocaleOverride}. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXComboBox< String > languageSelection;

    /** Appearance toggle: when off, modpack / version cards on the main menu
     *  and Library view render with the procedural gradient only — no
     *  background-image overlay. Backed by
     *  {@link ConfigManager#getShowPackBackgrounds}, default on.
     *
     *  @since 2026.3 */
    @SuppressWarnings( "unused" )
    @FXML
    io.github.palexdev.materialfx.controls.MFXToggleButton showPackBackgroundsToggle;

    /** Appearance toggle: wavy (Material 3 Expressive) or flat progress bars. Backed by
     *  {@link ConfigManager#getWavyProgress}, default on; applies to bars already on screen.
     *
     *  @since 2026.10 */
    @SuppressWarnings( "unused" )
    @FXML
    io.github.palexdev.materialfx.controls.MFXToggleButton wavyProgressToggle;

    /** Appearance toggle: reduce motion. Backed by {@link ConfigManager#getReduceMotion}, default
     *  off; applies immediately.
     *
     *  @since 2026.10 */
    @SuppressWarnings( "unused" )
    @FXML
    io.github.palexdev.materialfx.controls.MFXToggleButton reduceMotionToggle;

    /** Appearance toggle: colour each pack's detail window from its logo. Backed by
     *  {@link ConfigManager#getPackColors}, default on; applies to windows opened afterwards.
     *
     *  @since 2026.10 */
    @SuppressWarnings( "unused" )
    @FXML
    io.github.palexdev.materialfx.controls.MFXToggleButton packColorsToggle;

    /** Appearance: the interface scale, one button per {@link UiScale#PERCENTS} value. Applies at
     *  once and is saved straight away.
     *
     *  @since 2026.10 */
    @SuppressWarnings( "unused" )
    @FXML
    javafx.scene.layout.HBox uiScaleGroup;

    /** Appearance dropdown: how often a pack's logo + background cycle when the
     *  manifest declares multiple images (issue #43). Items are localized labels;
     *  the selected index maps to a token in
     *  {@link ConfigConstants#IMAGE_CYCLE_INTERVAL_OPTIONS}.
     *
     *  @since 3.6 */
    @SuppressWarnings( "unused" )
    @FXML
    MFXComboBox< String > imageCycleIntervalSelection;

    /** Appearance toggle: cycle a pack's images in a one-time shuffled order
     *  instead of manifest order. Backed by
     *  {@link ConfigManager#getImageCycleShuffle}, default off.
     *
     *  @since 3.6 */
    @SuppressWarnings( "unused" )
    @FXML
    io.github.palexdev.materialfx.controls.MFXToggleButton imageCycleShuffleToggle;

    /** Game tab: quick-pick JVM-args preset. Items come from {@link ConfigConstants#JVM_PRESET_NAMES};
     *  selecting one writes the matching {@link ConfigConstants#JVM_PRESET_ARGS} entry as the custom
     *  JVM args on save. A trailing "Custom" entry stands for args matching no preset and keeps them. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXComboBox< String > jvmPresetSelection;

    /** Game tab: generates JVM args tuned to the host CPU, total RAM, and the configured max heap via
     *  {@code HardwareTunedJvmArgs} and persists them as the custom JVM args. */
    @SuppressWarnings( "unused" )
    @FXML
    io.github.palexdev.materialfx.controls.MFXButton generateJvmArgsBtn;

    /** Game tab: summary line under {@link #generateJvmArgsBtn} showing the detected hardware inputs
     *  the recommendation is based on; kept in sync with the max-RAM spinner. */
    @SuppressWarnings( "unused" )
    @FXML
    javafx.scene.control.Label generateJvmArgsHint;

    // Pack-backup policy controls (Advanced tab). All four persist immediately via change
    // listeners rather than waiting for the Save button.

    /** Advanced tab: take an automatic pack backup before applying an update. Backed by
     *  {@link ConfigManager#getAutoBackupBeforeUpdate}. */
    @SuppressWarnings( "unused" )
    @FXML
    io.github.palexdev.materialfx.controls.MFXToggleButton autoBackupToggle;

    /** Advanced tab: include the world saves directory in pack backups. Backed by
     *  {@link ConfigManager#getBackupIncludeSaves}. */
    @SuppressWarnings( "unused" )
    @FXML
    io.github.palexdev.materialfx.controls.MFXToggleButton backupIncludeSavesToggle;

    /** Advanced tab: maximum number of backups retained per pack (0 = no cap). Backed by
     *  {@link ConfigManager#getMaxBackupsPerPack}. */
    @SuppressWarnings( "unused" )
    @FXML
    javafx.scene.control.Spinner< Integer > backupMaxCountSpinner;

    /** Advanced tab: maximum age in days a backup is retained (0 = no cap). Backed by
     *  {@link ConfigManager#getMaxBackupAgeDays}. */
    @SuppressWarnings( "unused" )
    @FXML
    javafx.scene.control.Spinner< Integer > backupMaxAgeDaysSpinner;

    /**
     * Announcement banner.
     *
     * @since 3.0
     */
    @SuppressWarnings( "unused" )
    @FXML
    Label announcement;

    /**
     * Help button in the top navbar. The button is declared in FXML to suppress the
     * corner-overlay injection done by {@link MCLauncherGuiWindow}; we wire its click
     * handler here using the same pattern as the main menu so the help topic comes
     * from {@link #getHelpTopic()}.
     *
     * @since 3.3
     */
    @SuppressWarnings( "unused" )
    @FXML
    Label helpBtn;

    /** Navbar offline indicator label, driven by {@link OfflineIndicator}. */
    @SuppressWarnings( "unused" )
    @FXML
    Label offlineLabel;

    /**
     * Announcement banner row constraints.
     *
     * @since 3.0
     */
    @SuppressWarnings( "unused" )
    @FXML
    RowConstraints announcementRow;

    /**
     * Progress bar. Displays the scan's progress on a scale from 0 to 1.
     *
     * @since 1.0
     */
    @SuppressWarnings( "unused" )
    @FXML
    MFXProgressBar scanProgressBar;

    /**
     * Scan output label.
     *
     * @since 3.0
     */
    @SuppressWarnings( "unused" )
    @FXML
    Label scanOutputLabel;

    /**
     * Scan output label.
     *
     * @since 3.0
     */
    @SuppressWarnings( "unused" )
    @FXML
    Label scanFolderLabel;

    /**
     * Security tab: mmcl:// deep-link kill switch. Mirrors
     * {@link ConfigManager#getUriHandlerEnabled()} —
     * see the {@code LauncherUriHandler} HTTPS + trusted-host gate.
     */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton uriHandlerToggle;

    /**
     * Security tab: the MCP server master switch. Mirrors
     * {@link ConfigManager#getMcpServerEnabled()}, which defaults to false —
     * until this is on, nothing binds a port or writes an endpoint file.
     */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton mcpServerToggle;

    /**
     * Security tab: whether read-only MCP tools skip the consent prompt.
     * Turning it off is the cautious user's single switch for forcing a
     * prompt on every tool call.
     */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton mcpAutoApproveToggle;

    /** Security tab: live MCP server status — port and connected client count. */
    @SuppressWarnings( "unused" )
    @FXML
    Label mcpStatusLabel;

    /** Security tab: which AI client the connection snippet is rendered for. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXComboBox< String > mcpClientSelection;

    /** Security tab: the ready-to-paste connection snippet for the selected client. */
    @SuppressWarnings( "unused" )
    @FXML
    javafx.scene.control.TextArea mcpSetupSnippet;

    /** Security tab: copies the snippet to the clipboard. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton mcpCopySetupBtn;

    /** Security tab: the loopback endpoint URL a client connects to. */
    @SuppressWarnings( "unused" )
    @FXML
    Label mcpEndpointLabel;

    /** Security tab: the bearer token, masked until revealed. */
    @SuppressWarnings( "unused" )
    @FXML
    Label mcpTokenLabel;

    /** Security tab: toggles between the masked and full token. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton mcpRevealTokenBtn;

    /** Security tab: copies the token to the clipboard. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton mcpCopyTokenBtn;

    /** Security tab: replaces the token, invalidating every configured client. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton mcpRegenTokenBtn;

    /** Whether the token is currently shown in full rather than masked. */
    private boolean mcpTokenRevealed = false;

    /**
     * Security tab: whether the MCP server exposes state-changing tools. Off by default —
     * enabling the server alone yields a read-only one.
     */
    @SuppressWarnings( "unused" )
    @FXML
    MFXToggleButton mcpAllowStateChangesToggle;

    /** Security tab: container the per-tool MCP permission rows are built into. */
    @SuppressWarnings( "unused" )
    @FXML
    javafx.scene.layout.VBox mcpToolPolicyList;

    /** Security tab: container the connected-MCP-client rows are built into. */
    @SuppressWarnings( "unused" )
    @FXML
    javafx.scene.layout.VBox mcpSessionList;

    /** Security tab: re-reads live MCP state, which nothing else pushes into this screen. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton mcpRefreshBtn;

    /**
     * How many activity rows the Settings pane renders. The log holds more; showing all of
     * them would turn one settings section into an unbounded wall of text.
     */
    private static final int MCP_ACTIVITY_ROWS_SHOWN = 15;

    /** Security tab: container the recent-MCP-activity rows are built into. */
    @SuppressWarnings( "unused" )
    @FXML
    javafx.scene.layout.VBox mcpActivityList;

    /** Security tab: discards the in-memory activity record. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton mcpClearActivityBtn;

    /** Security tab: how many "allow for this session" approvals are currently held. */
    @SuppressWarnings( "unused" )
    @FXML
    Label mcpGrantsLabel;

    /** Security tab: clears every session approval without touching permanent choices. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton mcpRevokeGrantsBtn;

    /**
     * Advanced tab: launcher-wide "Verify all game files" button.
     * Triggers a force-FULL verify across every installed modpack — runs
     * {@code pack.verifyAllFilesNow()} on each via
     * {@link com.micatechnologies.minecraft.launcher.utilities.VerifyAction#runForPacks}.
     * Reuses the launch-progress GUI for per-pack progress.
     *
     * @since 2026.3
     */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton verifyAllGameFilesBtn;

    /**
     * Adds the launcher itself to the Steam library.
     *
     * @since 2026.11
     */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton addLauncherToSteamBtn;

    /**
     * Advanced tab: launcher-wide default for the security-scan frequency.
     * The four-option combo backs
     * {@link com.micatechnologies.minecraft.launcher.config.ConfigManager#setDefaultScanFrequency}.
     * Per-pack overrides live in the modpack-detail-modal Advanced section.
     *
     * @since 2026.3
     */
    @SuppressWarnings( "unused" )
    @FXML
    MFXComboBox< String > defaultScanFrequencyCombo;

    /**
     * Advanced tab: CurseForge Core API key input + save / clear buttons +
     * status label. The field is a password-type input so the key isn't
     * shoulder-surfable while the user is typing it. Stored encrypted-at-
     * rest via {@link com.micatechnologies.minecraft.launcher.config.ConfigManager#setCurseForgeApiKey}
     * using the same machine-bound AES-256-GCM primitive that protects
     * the cached Minecraft auth tokens.
     *
     * @since 2026.3
     */
    @SuppressWarnings( "unused" )
    @FXML
    io.github.palexdev.materialfx.controls.MFXPasswordField curseForgeApiKeyField;

    /** Advanced tab: persists the entered CurseForge API key (encrypted at rest) via
     *  {@link ConfigManager#setCurseForgeApiKey}, then clears the input. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton curseForgeApiKeySaveBtn;

    /** Advanced tab: wipes any stored CurseForge API key without revealing it. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton curseForgeApiKeyClearBtn;

    /** Advanced tab: indicates whether a CurseForge API key is configured (never shows the value
     *  itself). Refreshed by {@link #refreshCurseForgeApiKeyStatus()}. */
    @SuppressWarnings( "unused" )
    @FXML
    Label curseForgeApiKeyStatusLabel;

    /**
     * Navigation buttons for settings category sidebar.
     *
     * @since 3.0
     */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton navAccount, navGame, navAppearance, navAdvanced, navNetwork, navSecurity, navSystem, navDiscord, navRgb, navAbout;

    // RGB tab controls — populated by setupRgbTab() and bound to the
    // RGB-integration settings under config keys "rgbEnable", "rgbBackend",
    // "rgbUsePackColors", "rgbHighlightKeys".

    /** RGB tab: master enable for RGB integration. Backed by {@link ConfigManager#getRgbEnable};
     *  toggling it restarts the RGB controller. */
    /** RGB tab: backend selection (Auto / OpenRGB / Chroma / Windows DL / Corsair / Aura / None).
     *  Selections map to config tokens by index via {@link #backendForIndex(int)}. */
    /** RGB tab: status chip showing connection state, refreshed by {@link #refreshRgbStatusChip()}. */
    /** RGB tab: enable the menu (idle) lighting effect. Backed by
     *  {@link ConfigManager#getRgbMenuEffectEnable}; toggling repaints immediately. */
    /** RGB tab: menu effect style (Solid / Breathe / Pulse / Cycle / Rainbow). Display names map to
     *  the {@code RGB_EFFECT_STYLE_*} config values. */
    /** RGB tab: derive effect colors from the active modpack's palette. Backed by
     *  {@link ConfigManager#getRgbUsePackColors}. */
    /** RGB tab: highlight gameplay keys (WASD etc.). Backed by
     *  {@link ConfigManager#getRgbHighlightKeys}. */
    /** RGB tab: flashes a fixed magenta test pattern across connected devices via
     *  {@link #runRgbConnectionTest()}. */
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXToggleButton rgbEnableToggle;
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXComboBox< String > rgbBackendCombo;
    @SuppressWarnings( "unused" ) @FXML javafx.scene.control.Label rgbStatusChip;
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXToggleButton rgbMenuEffectToggle;
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXComboBox< String > rgbEffectStyleSelection;
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXToggleButton rgbUsePackColorsToggle;
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXToggleButton rgbHighlightKeysToggle;
    @SuppressWarnings( "unused" ) @FXML MFXButton rgbTestBtn;

    // Per-backend Auto-mode integration toggles — let mixed-vendor rigs
    // run several backends at once (Razer + Windows DL etc.), or disable
    // an installed-but-unwanted vendor without leaving Auto.

    /** RGB tab: header label for the per-backend Auto-mode toggle section; shown only in Auto mode. */
    /** RGB tab: container for the per-backend Auto-mode toggles; shown only in Auto mode. */
    /** RGB tab (Auto mode): include the OpenRGB backend. Backed by
     *  {@link ConfigManager#getRgbEnableOpenRgb}. */
    /** RGB tab (Auto mode): include the native Razer Chroma backend. Backed by
     *  {@link ConfigManager#getRgbEnableChromaNative}. */
    /** RGB tab (Auto mode): include the REST Razer Chroma backend. Backed by
     *  {@link ConfigManager#getRgbEnableChromaRest}. */
    /** RGB tab (Auto mode): include the Windows Dynamic Lighting backend. Backed by
     *  {@link ConfigManager#getRgbEnableWindowsDl}. */
    /** RGB tab (Auto mode): include the Corsair iCUE backend. Backed by
     *  {@link ConfigManager#getRgbEnableCorsair}. */
    /** RGB tab (Auto mode): include the ASUS Aura backend. Backed by
     *  {@link ConfigManager#getRgbEnableAsusAura}. */
    /**
     * StackPane containing the category content panes.
     *
     * @since 3.0
     */
    @SuppressWarnings( "unused" ) @FXML javafx.scene.control.Label rgbAutoToggleHeader;
    @SuppressWarnings( "unused" ) @FXML javafx.scene.layout.VBox rgbAutoToggleBox;
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXToggleButton rgbEnableOpenRgbToggle;
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXToggleButton rgbEnableChromaNativeToggle;
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXToggleButton rgbEnableChromaRestToggle;
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXToggleButton rgbEnableWindowsDlToggle;
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXToggleButton rgbEnableCorsairToggle;
    @SuppressWarnings( "unused" ) @FXML io.github.palexdev.materialfx.controls.MFXToggleButton rgbEnableAsusAuraToggle;
    @SuppressWarnings( "unused" )
    @FXML
    StackPane settingsContent;

    /**
     * About / Attributions tab FXML controls.
     *
     * @since 3.2
     */
    /** About tab: application name label (static text from FXML). */
    /** About tab: application version label. */
    /** About tab: enable automatic launcher update checks. Backed by
     *  {@link ConfigManager#getLauncherUpdateCheckEnabled}. */
    /** About tab: opens the project website in the default browser. */
    /** About tab: opens the project source repository in the default browser. */
    /**
     * Account tab FXML controls.
     *
     * @since 3.0
     */
    /** Account tab: the logged-in player's avatar image. */
    @SuppressWarnings( "unused" ) @FXML Label     aboutAppNameLabel;
    @SuppressWarnings( "unused" ) @FXML Label     aboutVersionLabel;
    @SuppressWarnings( "unused" ) @FXML MFXToggleButton launcherUpdateCheckBox;
    @SuppressWarnings( "unused" ) @FXML MFXButton aboutWebsiteBtn;
    @SuppressWarnings( "unused" ) @FXML MFXButton aboutSourceBtn;
    @SuppressWarnings( "unused" )
    @FXML
    javafx.scene.image.ImageView accountAvatar;

    /** Account tab: the logged-in player's display name ({@code accountNameLabel}) and UUID
     *  ({@code accountUuidLabel}) labels. */
    @SuppressWarnings( "unused" )
    @FXML
    Label accountNameLabel, accountUuidLabel;

    /** Account tab: links and actions — open minecraft.net profile, open Microsoft account, log out,
     *  and add another account. */
    @SuppressWarnings( "unused" )
    @FXML
    MFXButton minecraftNetBtn, msAccountBtn, logoutBtn, addAccountBtn;

    /** Account tab: container rendering the archived (saved) accounts list, populated by
     *  {@link #rebuildSavedAccountsList()}. */
    @SuppressWarnings( "unused" )
    @FXML
    javafx.scene.layout.VBox savedAccountsList;

    /**
     * Array of nav buttons in category order, populated during setup.
     */
    private MFXButton[] navButtons;

    /** {@code true} while a security scan is running; flips the scan button into cancel mode. */
    boolean scanning         = false;
    /** {@code true} when the user cancelled the in-progress scan; consumed in the result summary. */
    boolean scanningCanceled = false;

    /** The thread running the folder scan started from this screen, so Cancel stops only it. */
    private volatile Thread scanThread;
    /** The folder targeted by the security scan; defaults to the launcher data directory. */
    File    scanFolder       = null;

    /**
     * Constructor for abstract scene class that initializes {@link #scene} and sets <code>this</code> as the FXML
     * controller.
     *
     * @param stage the JavaFX stage that will host this scene
     *
     * @throws IOException if unable to load FXML file specified
     */
    public MCLauncherSettingsGui( Stage stage ) throws IOException {
        super( stage );
    }

    /**
     * Constructor for abstract scene class that initializes {@link #scene} and sets <code>this</code> as the FXML
     * controller.
     *
     * @param stage  the JavaFX stage that will host this scene
     * @param width  the initial scene width in pixels
     * @param height the initial scene height in pixels
     *
     * @throws IOException if unable to load FXML file specified
     */
    @SuppressWarnings( "unused" )
    public MCLauncherSettingsGui( Stage stage, double width, double height ) throws IOException {
        super( stage, width, height );
    }

    /**
     * Abstract method: This method must return the resource path for the JavaFX scene FXML file.
     *
     * @return JavaFX scene FXML resource path
     */
    @Override
    String getSceneFxmlPath() {
        return "gui/settingsGUI.fxml";
    }

    /**
     * Abstract method: This method must return the name of the JavaFX scene.
     *
     * @return Java FX scene name
     */
    @Override
    String getSceneName() {
        return LocalizationManager.get( "main.navbar.settings" );
    }

    /**
     * Current max-heap setting in whole gigabytes (floored to at least 1), read from the
     * {@link #maxRamGb} spinner when it has a value, otherwise from persisted config.
     *
     * <p>The JVM-args hint and the "generate recommended args" action both need this value, and the
     * hint's initial {@code updateHint.run()} fires partway through {@link #setup()} — <em>before</em>
     * the max-RAM spinner's value factory is installed, at which point {@link Spinner#getValue()}
     * returns {@code null}. Reading through this helper avoids the NPE that otherwise blocks the
     * whole Settings screen from opening; once the spinner is initialized its value-change listener
     * re-runs the hint with the live value.</p>
     *
     * @return max heap in GB, never less than 1
     */
    private int currentMaxRamGb()
    {
        Double value = ( maxRamGb != null ) ? maxRamGb.getValue() : null;
        double gb = ( value != null ) ? value : ( ConfigManager.getMaxRam() / 1024.0 );
        return ( int ) Math.max( 1L, Math.round( gb ) );
    }

    /**
     * Performs all one-time initialization of the Settings scene and its {@code @FXML} controls.
     *
     * <p>This is the bulk of the controller's wiring: it installs the unsaved-changes guards on the
     * window-close and return-button paths, wires the Save / Save&amp;Restart / reset / import-export /
     * folder buttons, seeds every control from its backing {@link ConfigManager} key (RAM spinners,
     * theme and language dropdowns, JVM-preset picker, proxy fields, console-buffer and backup-policy
     * controls, the security-scan controls, the CurseForge key inputs, etc.), and registers the
     * sidebar navigation handlers. The Account, About, and RGB tabs have their heavier wiring
     * delegated to {@link #setupAccountTab()}, {@link #setupAboutTab()}, and {@link #setupRgbTab()}.
     * Finishes by selecting the Account category via {@link #showCategory(int)}.</p>
     *
     * <p>Several slow operations (system-RAM query via OSHI, the player avatar fetch) are dispatched
     * to worker threads so opening the screen never blocks the FX thread.</p>
     */
    @Override
    void setup() {
        // Configure window close -- X button should close the app, not navigate back
        stage.setOnCloseRequest( windowEvent -> {
            windowEvent.consume();
            SystemUtilities.spawnNewTask( () -> {
                if ( hasUnsavedChanges() ) {
                    int response = GUIUtilities.showQuestionMessage(
                            LocalizationManager.get( "dialog.settings.unsavedOnClose.title" ),
                            LocalizationManager.get( "dialog.settings.unsavedOnClose.header" ),
                            LocalizationManager.get( "dialog.settings.unsavedOnClose.body" ),
                            LocalizationManager.get( "dialog.settings.unsavedOnClose.button.saveAndClose" ),
                            LocalizationManager.get( "dialog.settings.unsavedOnClose.button.closeWithoutSaving" ),
                            stage );
                    if ( response == 1 ) {
                        // Save here, on this thread, so it has finished before teardown starts.
                        persistSettings();
                        LauncherCore.closeApp();
                    }
                    else if ( response == 2 ) {
                        LauncherCore.closeApp();
                    }
                    // Cancel (0) -- do nothing, stay on settings
                }
                else {
                    LauncherCore.closeApp();
                }
            } );
        } );

        // Configure return button
        returnBtn.setOnAction( actionEvent -> SystemUtilities.spawnNewTask( () -> {
            if ( hasUnsavedChanges() ) {
                int response = GUIUtilities.showQuestionMessage(
                        LocalizationManager.get( "dialog.settings.unsavedOnReturn.title" ),
                        LocalizationManager.get( "dialog.settings.unsavedOnReturn.header" ),
                        LocalizationManager.get( "dialog.settings.unsavedOnReturn.body" ),
                        LocalizationManager.get( "dialog.settings.unsavedOnReturn.button.save" ),
                        LocalizationManager.get( "dialog.settings.unsavedOnReturn.button.return" ),
                        stage );
                if ( response == 1 ) {
                    persistSettings();
                    try {
                        MCLauncherGuiController.goToMainGui();
                    }
                    catch ( IOException e ) {
                        Logger.logError( LocalizationManager.get( "log.settings.openMainGuiFailed" ) );
                        Logger.logThrowable( e );
                    }
                }
                else if ( response == 2 ) {
                    try {
                        MCLauncherGuiController.goToMainGui();
                    }
                    catch ( IOException e ) {
                        Logger.logError( LocalizationManager.get( "log.settings.openMainGuiFailed" ) );
                        Logger.logThrowable( e );
                    }
                }
            }
            else {
                try {
                    MCLauncherGuiController.goToMainGui();
                }
                catch ( IOException e ) {
                    Logger.logError( LocalizationManager.get( "log.settings.openMainGuiFailed" ) );
                    Logger.logThrowable( e );
                }
            }
        } ) );

        // Configure save button
        saveBtn.setOnAction( actionEvent -> SystemUtilities.spawnNewTask( () -> {
            persistSettings();

            // Recompute the pending-language state: after a plain Save the saved
            // override now matches the dropdown, so the Save & Restart shortcut
            // hides (the user chose to defer the relaunch). It reappears if they
            // change the language again.
            GUIUtilities.JFXPlatformRun( this::refreshSaveAndRestartButton );

            // Change save button text to indicate successful save
            GUIUtilities.JFXPlatformRun( () -> saveBtn.setText( LocalizationManager.get( "settings.saveBtn.saved" ) ) );

            // Schedule save button text to revert to normal after 5s
            SystemUtilities.spawnNewTask( () -> {
                try {
                    Thread.sleep( 5000 );
                }
                catch ( InterruptedException ignored ) {
                    Logger.logDebug( LocalizationManager.get( "log.settings.saveBtnResetInterrupted" ) );
                }
                GUIUtilities.JFXPlatformRun( () -> saveBtn.setText( LocalizationManager.get( "settings.saveBtn.label" ) ) );
            } );
        } ) );

        // Configure save & restart button — same persistence as Save, then a full
        // process relaunch so a just-saved language change takes effect everywhere
        // immediately. A language switch can't be fully applied in-process:
        // LocalizationManager caches its bundle and binds static-final translation
        // fields at class-load against the launch-time locale, so the in-process
        // restart loop only partially re-localizes. relaunchApp() spawns a fresh
        // JVM (falling back to an in-process restart in dev where there's no exe to
        // respawn). Shown only while a language change is pending (see
        // refreshSaveAndRestartButton).
        saveAndRestartBtn.setOnAction( actionEvent -> SystemUtilities.spawnNewTask( () -> {
            // A relaunch ends this process, which is quitting as far as running games are
            // concerned (their logs stop being saved), so it asks the same question.
            if ( !MCLauncherGuiController.confirmQuitWhileGamesRun() ) {
                return;
            }
            persistSettings();
            LauncherCore.relaunchApp();
        } ) );

        // Configure reset launcher button
        resetLauncherBtn.setOnAction( actionEvent -> SystemUtilities.spawnNewTask( () -> {
            // A running game holds files in the launcher folder (its pack, libraries and
            // Java runtime), so the reset could only half-delete it. Refuse until it stops.
            if ( com.micatechnologies.minecraft.launcher.game.session.GameSessionRegistry.get().hasActive() ) {
                GUIUtilities.showWarningMessage(
                        LocalizationManager.get( "dialog.settings.resetLauncher.gamesRunning" ), stage );
                return;
            }
            int response = GUIUtilities.showQuestionMessage(
                    LocalizationManager.get( "dialog.settings.resetLauncher.title" ),
                    LocalizationManager.get( "dialog.settings.resetLauncher.header" ),
                    LocalizationManager.get( "dialog.settings.resetLauncher.body" ),
                    LocalizationManager.get( "dialog.settings.resetLauncher.button.reset" ),
                    LocalizationManager.get( "dialog.settings.resetLauncher.button.back" ),
                    stage );
            if ( response != 1 ) {
                return;
            }
            // Deletes the folder and starts a fresh process, so no config or account held in
            // this JVM's memory can be written back over the reset.
            LauncherCore.resetLauncherAndRelaunch();
        } ) );

        // Configure reset runtime button
        resetRuntimeBtn.setOnAction( event -> SystemUtilities.spawnNewTask( () -> {
            if ( hasUnsavedChanges() ) {
                int response = GUIUtilities.showQuestionMessage(
                        LocalizationManager.get( "dialog.settings.unsavedOnResetRuntime.title" ),
                        LocalizationManager.get( "dialog.settings.unsavedOnResetRuntime.header" ),
                        LocalizationManager.get( "dialog.settings.unsavedOnResetRuntime.body" ),
                        LocalizationManager.get( "dialog.settings.unsavedOnResetRuntime.button.saveAndReset" ),
                        LocalizationManager.get( "dialog.settings.unsavedOnResetRuntime.button.resetOnly" ),
                        stage );
                // Save first
                if ( response == 1 ) {
                    persistSettings();
                }
                // Cancel
                else if ( response != 2 ) {
                    return;
                }
            }

            int response = GUIUtilities.showQuestionMessage(
                    LocalizationManager.get( "dialog.settings.resetRuntime.title" ),
                    LocalizationManager.get( "dialog.settings.resetRuntime.header" ),
                    LocalizationManager.get( "dialog.settings.resetRuntime.body" ),
                    LocalizationManager.get( "dialog.settings.resetRuntime.button.reset" ),
                    LocalizationManager.get( "dialog.settings.resetRuntime.button.back" ),
                    stage );
            if ( response != 1 ) {
                return;
            }

            // Clear all installed runtimes
            java.util.List< java.util.Map< String, String > > runtimes = RuntimeManager.getInstalledRuntimes();
            for ( java.util.Map< String, String > rt : runtimes ) {
                try {
                    RuntimeManager.clearRuntime( rt.get( "component" ) );
                }
                catch ( IOException e ) {
                    Logger.logError( LocalizationManager.format( "log.settings.deleteRuntimeFailed", rt.get( "component" ), e.getMessage() ) );
                }
            }
            Logger.logStd( LocalizationManager.get( "log.settings.runtimesCleared" ) );

            //Return to the settings window
            try {
                MCLauncherGuiController.goToSettingsGui();
            }
            catch ( IOException e ) {
                Logger.logError( LocalizationManager.get( "log.settings.reloadSettingsFailed" ) );
                Logger.logThrowable( e );
                LauncherCore.closeApp();
            }
        } ) );

        // Configure manage runtimes button
        manageRuntimeBtn.setOnAction( event -> SystemUtilities.spawnNewTask( () -> {
            try {
                MCLauncherGuiController.goToRuntimeGui();
            }
            catch ( IOException e ) {
                Logger.logError( LocalizationManager.get( "log.settings.openRuntimeGuiFailed" ) );
                Logger.logThrowable( e );
            }
        } ) );

        // Configure open launcher folder button
        exportSettingsBtn.setOnAction( event -> {
            javafx.stage.FileChooser fileChooser = new javafx.stage.FileChooser();
            fileChooser.setTitle( LocalizationManager.get( "dialog.fileChooser.exportSettings.title" ) );
            fileChooser.setInitialFileName(
                    LocalizationManager.get( "dialog.settings.exportSettings.defaultFilename" ) );
            fileChooser.getExtensionFilters().add(
                    new javafx.stage.FileChooser.ExtensionFilter(
                            LocalizationManager.get( "dialog.fileChooser.json.filter" ), "*.json" ) );
            java.io.File file = fileChooser.showSaveDialog( stage );
            if ( file != null ) {
                SystemUtilities.spawnNewTask( () -> {
                    boolean ok = ConfigManager.exportConfig( file );
                    GUIUtilities.JFXPlatformRun( () -> {
                        if ( ok ) {
                            exportSettingsBtn.setText( LocalizationManager.get( "settings.exportBtn.success" ) );
                        }
                        else {
                            exportSettingsBtn.setText( LocalizationManager.get( "settings.exportBtn.failed" ) );
                        }
                    } );
                    SystemUtilities.spawnNewTask( () -> {
                        try { Thread.sleep( 2000 ); } catch ( InterruptedException ignored ) {}
                        GUIUtilities.JFXPlatformRun( () -> exportSettingsBtn.setText( LocalizationManager.get( "settings.exportBtn.label" ) ) );
                    } );
                } );
            }
        } );

        importSettingsBtn.setOnAction( event -> {
            javafx.stage.FileChooser fileChooser = new javafx.stage.FileChooser();
            fileChooser.setTitle( LocalizationManager.get( "settings.fileChooser.importTitle" ) );
            fileChooser.getExtensionFilters().add(
                    new javafx.stage.FileChooser.ExtensionFilter(
                            LocalizationManager.get( "dialog.fileChooser.json.filter" ), "*.json" ) );
            java.io.File file = fileChooser.showOpenDialog( stage );
            if ( file != null ) {
                SystemUtilities.spawnNewTask( () -> {
                    // Nothing applies until the user has seen every change the file would make.
                    com.micatechnologies.minecraft.launcher.config.SettingsTransfer.Plan plan =
                            ConfigManager.planImport( file );
                    boolean ok = plan != null && confirmSettingsImport( plan )
                            && ConfigManager.applyImport( plan );
                    if ( plan != null && !ok ) {
                        // Declined, or nothing to change: leave the button as it was.
                        return;
                    }
                    GUIUtilities.JFXPlatformRun( () -> {
                        if ( ok ) {
                            importSettingsBtn.setText( LocalizationManager.get( "settings.importBtn.success" ) );
                            // Reload the settings GUI to reflect imported values
                            try {
                                MCLauncherGuiController.goToSettingsGui();
                            }
                            catch ( IOException e ) {
                                Logger.logErrorSilent( LocalizationManager.get( "log.settings.reloadAfterImportFailed" ) );
                            }
                        }
                        else {
                            importSettingsBtn.setText( LocalizationManager.get( "settings.importBtn.failed" ) );
                            SystemUtilities.spawnNewTask( () -> {
                                try { Thread.sleep( 2000 ); } catch ( InterruptedException ignored ) {}
                                GUIUtilities.JFXPlatformRun(
                                        () -> importSettingsBtn.setText( LocalizationManager.get( "settings.importBtn.label" ) ) );
                            } );
                        }
                    } );
                } );
            }
        } );

        openFolderBtn.setOnAction( event -> SystemUtilities.spawnNewTask( () -> {
            try {
                java.io.File launcherFolder = SynchronizedFileManager.getSynchronizedFile(
                        LocalPathManager.getLauncherLocalPath() );
                if ( !launcherFolder.exists() ) {
                    launcherFolder.mkdirs();
                }
                java.awt.Desktop.getDesktop().open( launcherFolder );
            }
            catch ( Exception e ) {
                Logger.logError( LocalizationManager.get( "log.settings.openLauncherFolderFailed" ) );
                Logger.logThrowable( e );
            }
        } ) );

        // Display announcements if present
        String announcementText = AnnouncementManager.getAnnouncementConfig();
        if ( announcementText.length() > 0 ) {
            announcement.setText( announcementText );
            announcement.setMinHeight( 40 );
            announcementRow.setMinHeight( 40 );
        }
        else {
            announcement.setMaxHeight( 0 );
            announcementRow.setMaxHeight( 0 );
        }

        // Load version information
        if ( LauncherConstants.LAUNCHER_IS_DEV ) {
            versionLabel.setText( LocalizationManager.get( "settings.versionLabel.devMode" ) );
        }
        else {
            versionLabel.setText( LocalizationManager.format( "settings.versionLabel.normal", LauncherConstants.LAUNCHER_APPLICATION_VERSION ) );
        }

        // Set and configure resizable windows check box
        windowResizeCheckBox.setSelected( ConfigManager.getResizableWindows() );

        // Set and configure debug mode check box
        debugCheckBox.setSelected( ConfigManager.getDebugLogging() );
        debugCheckBox.setDisable( LauncherConstants.LAUNCHER_IS_DEV );

        // Set and configure Discord RPC check box. Previously disabled in dev mode to
        // keep the prod Discord app cleaner, but there's no actual technical restriction
        // — the IPC client doesn't care about LAUNCHER_IS_DEV. With dev-mode RPC unlocked,
        // contributors can verify rich-presence behavior end-to-end without needing a
        // production build. (If a distinct dev Discord application is set up later, swap
        // DiscordRpcUtility.CLIENT_ID to a LAUNCHER_IS_DEV-gated picker so dev sessions
        // surface as "Mica Minecraft DEV" instead of polluting the prod app's stats.)
        discordCheckBox.setSelected( ConfigManager.getDiscordRpcEnable() );

        // Set and configure Discord invites check box
        discordInvitesCheckBox.setSelected( ConfigManager.getDiscordInvitesEnable() );

        // Populate theme selection dropdown
        themeSelection.getItems().clear();
        themeSelection.getItems().addAll( ConfigConstants.ALLOWED_THEMES );
        // Items stay the saved theme ids; only the shown text is localized.
        themeSelection.setConverter( SettingsOptionLabels.converter( SettingsOptionLabels.THEME_KEYS ) );

        // Populate language selection dropdown. First item is the "Use OS
        // Language (detected: <name>)" sentinel — selecting it clears the
        // config override so the next startup falls back to
        // LocaleBootstrap.detectOsLocale. Concrete entries follow, listed
        // in SupportedLocales by global speaker count. Display names are
        // written in the target language so the dropdown reads correctly
        // even when the user can't read the launcher's current UI
        // language (a Spanish speaker on an English-UI launcher sees
        // "Español" rather than "Spanish").
        if ( languageSelection != null ) {
            languageSelection.getItems().clear();
            // Item 0 is the OS-default sentinel; item i > 0 is SupportedLocales.ENTRIES[i - 1].
            // Selections map back to a tag by index (overrideTagForIndex), never by label.
            String osDetectedName = com.micatechnologies.minecraft.launcher.consts.localization
                    .LocaleBootstrap.detectOsLocale()
                    .getDisplayName( LocalizationManager.currentLocale() );
            languageSelection.getItems().add(
                    LocalizationManager.format( "settings.language.osDefault", osDetectedName ) );
            for ( var entry : com.micatechnologies.minecraft.launcher.consts.localization
                    .SupportedLocales.ENTRIES ) {
                languageSelection.getItems().add( entry.displayName() );
            }
            // Pick the item corresponding to the saved override, or the
            // OS-default sentinel when no override is set.
            String savedTag = ConfigManager.getLocaleOverride();
            if ( savedTag == null || savedTag.isBlank() ) {
                languageSelection.selectFirst();
            }
            else {
                int matchedIndex = -1;
                var entries = com.micatechnologies.minecraft.launcher.consts.localization.SupportedLocales.ENTRIES;
                for ( int i = 0; i < entries.size(); i++ ) {
                    if ( entries.get( i ).tag().equalsIgnoreCase( savedTag ) ) {
                        matchedIndex = i + 1;
                        break;
                    }
                }
                if ( matchedIndex > 0 ) {
                    languageSelection.selectIndex( matchedIndex );
                }
                else {
                    // Override is set to something we don't ship — fall back
                    // to the OS-default sentinel rather than silently leave
                    // it pointing nowhere.
                    languageSelection.selectFirst();
                }
            }

            // Reveal the Save & Restart shortcut whenever the dropdown moves to a
            // language different from the saved override (and hide it again on
            // revert). The listener fires after the initial selectItem/selectFirst
            // above, so seed the correct hidden state explicitly afterwards.
            languageSelection.selectedIndexProperty().addListener(
                    ( obs, oldV, newV ) -> refreshSaveAndRestartButton() );
            refreshSaveAndRestartButton();
        }

        // Pack-background display toggle (Appearance tab). Writes back to config
        // on change so the next card-grid rebuild on the main menu / Library
        // view picks up the new state. Already-rendered cards keep their
        // current visuals until the user navigates away and back — no need to
        // force a global rebuild from the Settings panel.
        if ( showPackBackgroundsToggle != null ) {
            showPackBackgroundsToggle.setSelected( ConfigManager.getShowPackBackgrounds() );
            showPackBackgroundsToggle.selectedProperty().addListener(
                    ( obs, oldV, newV ) -> ConfigManager.setShowPackBackgrounds(
                            Boolean.TRUE.equals( newV ) ) );
        }

        // Wavy progress toggle (Appearance tab): saved and applied live to every bar.
        if ( wavyProgressToggle != null ) {
            wavyProgressToggle.setSelected( ConfigManager.getWavyProgress() );
            wavyProgressToggle.selectedProperty().addListener( ( obs, oldV, newV ) -> {
                boolean wavy = Boolean.TRUE.equals( newV );
                ConfigManager.setWavyProgress( wavy );
                WavyProgressBar.setWavyEnabled( wavy );
            } );
        }

        // Reduce motion toggle (Appearance tab): saved and applied immediately.
        if ( reduceMotionToggle != null ) {
            reduceMotionToggle.setSelected( ConfigManager.getReduceMotion() );
            reduceMotionToggle.selectedProperty().addListener( ( obs, oldV, newV ) -> {
                boolean reduce = Boolean.TRUE.equals( newV );
                ConfigManager.setReduceMotion( reduce );
                Motion.setReduceMotion( reduce );
            } );
        }

        // Interface scale (Appearance tab).
        if ( uiScaleGroup != null ) {
            buildUiScaleGroup();
        }

        // Colour from modpack art (Appearance tab): read when a detail window opens.
        if ( packColorsToggle != null ) {
            packColorsToggle.setSelected( ConfigManager.getPackColors() );
            packColorsToggle.selectedProperty().addListener(
                    ( obs, oldV, newV ) -> ConfigManager.setPackColors( Boolean.TRUE.equals( newV ) ) );
        }

        // Multi-image cycle interval (Appearance tab). The combo shows localized
        // labels; selection maps back to a canonical token. On change we write the
        // token AND reconfigure the live cycle clock so the new cadence takes effect
        // immediately without a restart.
        if ( imageCycleIntervalSelection != null ) {
            imageCycleIntervalSelection.getItems().clear();
            for ( String token : ConfigConstants.IMAGE_CYCLE_INTERVAL_OPTIONS ) {
                imageCycleIntervalSelection.getItems().add( cycleIntervalLabel( token ) );
            }
            String savedToken = ConfigManager.getImageCycleInterval();
            int savedIdx = ConfigConstants.IMAGE_CYCLE_INTERVAL_OPTIONS.indexOf( savedToken );
            imageCycleIntervalSelection.selectItem(
                    cycleIntervalLabel( savedIdx >= 0
                                        ? savedToken
                                        : ConfigConstants.IMAGE_CYCLE_INTERVAL_DEFAULT ) );
            // On change, map the chosen label back to its token, persist it, and
            // reconfigure the live clock so the new cadence applies without a restart.
            imageCycleIntervalSelection.setOnAction( e -> {
                String label = imageCycleIntervalSelection.getValue();
                for ( String token : ConfigConstants.IMAGE_CYCLE_INTERVAL_OPTIONS ) {
                    if ( cycleIntervalLabel( token ).equals( label ) ) {
                        ConfigManager.setImageCycleInterval( token );
                        ModpackImageCycleClock.getInstance().reconfigure();
                        break;
                    }
                }
            } );
        }

        // Multi-image cycle shuffle toggle (Appearance tab).
        if ( imageCycleShuffleToggle != null ) {
            imageCycleShuffleToggle.setSelected( ConfigManager.getImageCycleShuffle() );
            imageCycleShuffleToggle.selectedProperty().addListener(
                    ( obs, oldV, newV ) -> ConfigManager.setImageCycleShuffle(
                            Boolean.TRUE.equals( newV ) ) );
        }

        // Populate JVM preset selection dropdown
        jvmPresetSelection.getItems().clear();
        jvmPresetSelection.getItems().addAll( ConfigConstants.JVM_PRESET_NAMES );
        // A last "Custom" entry stands for args that match no preset (generated or hand-edited).
        // Selecting it keeps whatever args are saved; only picking a real preset replaces them.
        jvmPresetSelection.getItems().add( LocalizationManager.get( "settings.jvmPreset.custom" ) );
        jvmPresetSelection.setConverter( SettingsOptionLabels.converter( SettingsOptionLabels.JVM_PRESET_KEYS ) );
        selectJvmPresetFor( ConfigManager.getCustomJvmArgs() );

        // "Generate recommended args" — produces a JVM args string tuned to
        // the host's CPU + total-RAM + the launcher's max-heap setting via
        // HardwareTunedJvmArgs. The static PRESET dropdown stays as a quick-
        // pick alternative; this button is for users who want something
        // tuned to their box rather than the one-size-fits-most Aikar's
        // flags. The summary hint below the button shows the detected
        // inputs so the user can sanity-check.
        if ( generateJvmArgsBtn != null ) {
            Runnable updateHint = () -> {
                int maxRam = currentMaxRamGb();
                if ( generateJvmArgsHint != null ) {
                    generateJvmArgsHint.setText( com.micatechnologies.minecraft.launcher.utilities
                            .HardwareTunedJvmArgs.summary( maxRam ) );
                }
            };
            updateHint.run();
            // Keep the hint synced when the user changes the max-RAM
            // spinner — the recommendation depends on it.
            maxRamGb.valueProperty().addListener( ( obs, oldV, newV ) -> updateHint.run() );
            TooltipManager.install( generateJvmArgsBtn,
                    LocalizationManager.get( "tooltip.settings.generateJvmArgs" ) );
            generateJvmArgsBtn.setOnAction( e -> SystemUtilities.spawnNewTask( () -> {
                int maxRam = currentMaxRamGb();
                String generated = com.micatechnologies.minecraft.launcher.utilities
                        .HardwareTunedJvmArgs.generate( maxRam );
                // Persist as customJvmArgs and point the preset picker at what was
                // saved (normally "Custom"), so a later Save keeps the generated args
                // instead of overwriting them with the previously selected preset.
                ConfigManager.setCustomJvmArgs( generated );
                GUIUtilities.JFXPlatformRun( () -> selectJvmPresetFor( generated ) );
                com.micatechnologies.minecraft.launcher.utilities.NotificationManager.success(
                        LocalizationManager.get( "notification.settings.jvmArgsGenerated.title" ),
                        LocalizationManager.get( "notification.settings.jvmArgsGenerated.body" ) );
                Logger.logStd( LocalizationManager.format( "log.settings.generatedJvmArgs", generated ) );
            } ) );
        }

        // Set and configure enhanced logging check box
        enhancedLoggingCheckBox.setSelected( ConfigManager.getEnhancedLogging() );

        // Set and configure in-game console check box
        inGameConsoleCheckBox.setSelected( ConfigManager.getInGameConsoleEnable() );

        // Console log buffer-size dropdown. Presets live in ConfigConstants;
        // 0 maps to "Unlimited". Selection saved through the existing Save
        // button so it follows the rest of the settings flow.
        if ( consoleLogMaxLinesSelection != null ) {
            java.util.List< String > labels = new java.util.ArrayList<>();
            for ( int p : ConfigConstants.CONSOLE_LOG_MAX_LINES_PRESETS ) {
                labels.add( p <= 0
                        ? LocalizationManager.get( "settings.consoleLogMaxLines.unlimited" )
                        : LocalizationManager.format( "settings.consoleLogMaxLines.lines",
                                                        java.text.NumberFormat.getInstance().format( p ) ) );
            }
            consoleLogMaxLinesSelection.setItems(
                    javafx.collections.FXCollections.observableArrayList( labels ) );
            int current = ConfigManager.getConsoleLogMaxLines();
            int matchedIdx = 0;
            for ( int i = 0; i < ConfigConstants.CONSOLE_LOG_MAX_LINES_PRESETS.length; i++ ) {
                if ( ConfigConstants.CONSOLE_LOG_MAX_LINES_PRESETS[ i ] == current ) {
                    matchedIdx = i;
                    break;
                }
            }
            consoleLogMaxLinesSelection.selectItem( labels.get( matchedIdx ) );
        }

        // Set and configure battery throttle check box
        batteryThrottleCheckBox.setSelected( ConfigManager.getBatteryThrottleEnable() );

        // Set and configure LWJGL ARM64 patching check box
        lwjglArmPatchCheckBox.setSelected( ConfigManager.getLwjglArmPatchEnable() );

        // Pack-backup policy. Live listeners persist on change so the
        // settings panel doesn't need an explicit "save" — same pattern as
        // the other Advanced toggles above. Spinners are clamped at the
        // setter level (negative values floor to 0 which means "no cap").
        if ( autoBackupToggle != null ) {
            autoBackupToggle.setSelected( ConfigManager.getAutoBackupBeforeUpdate() );
            autoBackupToggle.selectedProperty().addListener( ( obs, oldV, newV ) ->
                    ConfigManager.setAutoBackupBeforeUpdate( Boolean.TRUE.equals( newV ) ) );
        }
        if ( backupIncludeSavesToggle != null ) {
            backupIncludeSavesToggle.setSelected( ConfigManager.getBackupIncludeSaves() );
            backupIncludeSavesToggle.selectedProperty().addListener( ( obs, oldV, newV ) ->
                    ConfigManager.setBackupIncludeSaves( Boolean.TRUE.equals( newV ) ) );
        }
        if ( backupMaxCountSpinner != null ) {
            backupMaxCountSpinner.setValueFactory( new SpinnerValueFactory.IntegerSpinnerValueFactory(
                    0, 100, ConfigManager.getMaxBackupsPerPack() ) );
            backupMaxCountSpinner.setEditable( true );
            backupMaxCountSpinner.valueProperty().addListener( ( obs, oldV, newV ) -> {
                if ( newV != null ) ConfigManager.setMaxBackupsPerPack( newV );
            } );
        }
        if ( backupMaxAgeDaysSpinner != null ) {
            backupMaxAgeDaysSpinner.setValueFactory( new SpinnerValueFactory.IntegerSpinnerValueFactory(
                    0, 365, ConfigManager.getMaxBackupAgeDays() ) );
            backupMaxAgeDaysSpinner.setEditable( true );
            backupMaxAgeDaysSpinner.valueProperty().addListener( ( obs, oldV, newV ) -> {
                if ( newV != null ) ConfigManager.setMaxBackupAgeDays( newV );
            } );
        }

        // Populate proxy settings
        proxyEnableCheckBox.setSelected( ConfigManager.getProxyEnable() );
        proxyHostField.setText( ConfigManager.getProxyHost() );
        proxyPortSpinner.setValueFactory(
                new SpinnerValueFactory.IntegerSpinnerValueFactory( 1, 65535, ConfigManager.getProxyPort() ) );
        proxyPortSpinner.setEditable( true );
        proxyTypeSelection.getItems().clear();
        proxyTypeSelection.getItems().addAll( ConfigConstants.PROXY_TYPES );
        proxyTypeSelection.selectItem( ConfigManager.getProxyType() );

        // Load system RAM config label off the JavaFX Application Thread.
        // OSHI's first hardware query shells out to the OS and can stall
        // for several seconds (notably on macOS), which would freeze the
        // whole UI — including the menu-bar transition that opened this
        // screen — until it returns. Compute on a worker, then push the
        // result back to the label via the FX thread.
        SystemUtilities.spawnNewTask( () -> {
            try {
                SystemInfo systemInfo = new SystemInfo();
                long memTotalRaw = systemInfo.getHardware().getMemory().getTotal();
                long memAvailRaw = systemInfo.getHardware().getMemory().getAvailable();
                double memTotal = memTotalRaw / 1024.0 / 1024.0 / 1024.0;
                double memAvail = memAvailRaw / 1024.0 / 1024.0 / 1024.0;
                double memUsed = memTotal - memAvail;
                GUIUtilities.JFXPlatformRun( () -> sysRamLabel.setText(
                        LocalizationManager.format( "settings.sysRamLabel",
                                                    Precision.round( memTotal, 2 ),
                                                    Precision.round( memUsed, 2 ) ) ) );
            }
            catch ( Exception e ) {
                Logger.logError( LocalizationManager.get( "log.settings.queryMemoryFailed" ) );
                Logger.logThrowable( e );
            }
        } );

        // Calculate configured RAM amounts in GB
        final double minRamGbVal = ConfigManager.getMinRam() / 1024.0;
        final double maxRamGbVal = ConfigManager.getMaxRam() / 1024.0;

        // Populate and configure minimum RAM dropdown
        minRamGb.setEditable( true );
        double correctedMaxForMin = Math.min( LauncherConstants.SETTINGS_MIN_RAM_MAX, maxRamGbVal );
        minRamGb.setValueFactory(
                new SpinnerValueFactory.DoubleSpinnerValueFactory( LauncherConstants.SETTINGS_MIN_RAM_MIN,
                                                                   correctedMaxForMin, minRamGbVal, 0.1 ) );
        minRamListener = ( observable, oldValue, newValue ) -> {
            double newValWithMinForMax = Math.max( LauncherConstants.SETTINGS_MAX_RAM_MIN, newValue );
            ( ( SpinnerValueFactory.DoubleSpinnerValueFactory ) maxRamGb.getValueFactory() ).setMin(
                    newValWithMinForMax );
        };
        minRamGb.getValueFactory().valueProperty().addListener( minRamListener );

        // Populate and configure maximum RAM dropdown
        maxRamGb.setEditable( true );
        double correctedMinForMax = Math.max( LauncherConstants.SETTINGS_MAX_RAM_MIN, minRamGbVal );
        maxRamGb.setValueFactory( new SpinnerValueFactory.DoubleSpinnerValueFactory( correctedMinForMax,
                                                                                     LauncherConstants.SETTINGS_MAX_RAM_MAX,
                                                                                     maxRamGbVal, 0.1 ) );
        maxRamListener = ( observable, oldValue, newValue ) -> {
            double newValWithMaxForMin = Math.min( LauncherConstants.SETTINGS_MIN_RAM_MAX, newValue );
            ( ( SpinnerValueFactory.DoubleSpinnerValueFactory ) minRamGb.getValueFactory() ).setMax(
                    newValWithMaxForMin );
        };
        maxRamGb.getValueFactory().valueProperty().addListener( maxRamListener );

        // Configure scan buttons/labels
        scanning = false;
        scanFolder = SynchronizedFileManager.getSynchronizedFile( LocalPathManager.getLauncherLocalPath() );
        scanFolderLabel.setText( LocalizationManager.format( "settings.scanFolderLabel", scanFolder ) );
        scanFolderBtn.setVisible( true );
        scanProgressBar.setVisible( false );
        scanOutputLabel.setVisible( false );
        scanFolderBtn.setOnAction( actionEvent -> {
            DirectoryChooser directoryChooser = new DirectoryChooser();
            directoryChooser.setTitle( LocalizationManager.get( "settings.scanFolderDialog.title" ) );
            directoryChooser.setInitialDirectory( scanFolder );
            File selectedDirectory = directoryChooser.showDialog( MCLauncherGuiController.getTopStageOrNull() );
            if ( selectedDirectory != null ) {
                scanFolder = selectedDirectory;
                scanFolderLabel.setText( LocalizationManager.format( "settings.scanFolderLabel", scanFolder ) );
            }
        } );
        scanBtn.setOnAction( actionEvent -> {
            if ( scanning ) {
                scanningCanceled = true;
                Thread running = scanThread;
                if ( running != null ) {
                    Main.cancelScansStartedBy( running );
                }
            }
            else {
                if ( scanFolder != null ) {
                    SystemUtilities.spawnNewTask( () -> {
                        // Update GUI
                        GUIUtilities.JFXPlatformRun( () -> {
                            scanBtn.setText( LocalizationManager.get( "settings.scanBtn.cancel" ) );
                            scanFolderBtn.setDisable( true );
                            scanFolderBtn.setVisible( false );
                            scanProgressBar.setVisible( true );
                            scanOutputLabel.setVisible( true );
                            saveBtn.setDisable( true );
                            returnBtn.setDisable( true );
                        } );

                        // Run scan
                        scanning = true;
                        scanThread = Thread.currentThread();
                        try {
                            GUIUtilities.JFXPlatformRun( () -> scanProgressBar.setProgress( 0.0 ) );
                            scanSelectedFolder();
                            GUIUtilities.JFXPlatformRun( () -> scanProgressBar.setProgress( 1.0 ) );
                        }
                        catch ( Exception e ) {
                            GUIUtilities.JFXPlatformRun( () -> scanOutputLabel.setText(
                                    LocalizationManager.get( "settings.scanOutputLabel.failed" ) ) );
                            Logger.logError( LocalizationManager.get( "log.settings.scanFailed" ) );
                            Logger.logThrowable( e );
                        }
                        scanning = false;
                        scanThread = null;

                        // Restore GUI
                        GUIUtilities.JFXPlatformRun( () -> {
                            saveBtn.setDisable( false );
                            returnBtn.setDisable( false );
                            scanProgressBar.setVisible( false );
                            scanFolderBtn.setVisible( true );
                            scanBtn.setText( LocalizationManager.get( "settings.scanBtn.label" ) );
                            scanFolderBtn.setDisable( false );
                        } );
                    } );
                }
                else {
                    Logger.logWarning( LocalizationManager.get( "log.settings.noFolderSelected" ) );
                }
            }
        } );

        // mmcl:// deep-link toggle. Read once into the checkbox; listener writes back on
        // change. Defaults true via ConfigConstants.URI_HANDLER_ENABLED_DEFAULT, so the
        // box is checked for fresh installs.
        if ( uriHandlerToggle != null ) {
            uriHandlerToggle.setSelected( ConfigManager.getUriHandlerEnabled() );
            uriHandlerToggle.selectedProperty().addListener(
                    ( obs, oldV, newV ) -> ConfigManager.setUriHandlerEnabled( newV ) );
        }

        // MCP server toggles. Flipping the master switch starts or stops the listener
        // immediately rather than waiting for a restart -- a user turning it off expects the
        // port closed and the endpoint file gone now, not at next launch.
        if ( mcpServerToggle != null ) {
            mcpServerToggle.setSelected( ConfigManager.getMcpServerEnabled() );
            mcpServerToggle.selectedProperty().addListener( ( obs, oldV, newV ) -> {
                ConfigManager.setMcpServerEnabled( newV );
                com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.refresh();
                refreshMcpStatusLabel();
            } );
        }
        if ( mcpAutoApproveToggle != null ) {
            mcpAutoApproveToggle.setSelected( ConfigManager.getMcpAutoApproveReadOnly() );
            mcpAutoApproveToggle.selectedProperty().addListener(
                    ( obs, oldV, newV ) -> ConfigManager.setMcpAutoApproveReadOnly( newV ) );
        }
        // Changing which tools exist means rebuilding the registry, so this restarts the
        // server the same way the master switch does.
        if ( mcpAllowStateChangesToggle != null ) {
            mcpAllowStateChangesToggle.setSelected( ConfigManager.getMcpAllowStateChanges() );
            mcpAllowStateChangesToggle.selectedProperty().addListener( ( obs, oldV, newV ) -> {
                ConfigManager.setMcpAllowStateChanges( newV );
                com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.refresh();
                refreshMcpStatusLabel();
            } );
        }
        buildMcpToolPolicyRows();
        if ( mcpRevokeGrantsBtn != null ) {
            mcpRevokeGrantsBtn.setOnAction( e -> {
                com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.getGrants().revokeAll();
                refreshMcpStatusLabel();
            } );
        }
        if ( mcpRefreshBtn != null ) {
            mcpRefreshBtn.setOnAction( e -> refreshMcpStatusLabel() );
        }
        buildMcpClientSetup();
        if ( mcpClearActivityBtn != null ) {
            mcpClearActivityBtn.setOnAction( e -> {
                com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.getActivity().clear();
                refreshMcpStatusLabel();
            } );
        }
        refreshMcpStatusLabel();

        // Default scan-frequency combo. Stored as the enum name; combo is keyed by
        // display label so renames of the user-facing copy don't shift the index.
        if ( defaultScanFrequencyCombo != null ) {
            com.micatechnologies.minecraft.launcher.game.modpack.ScanFrequency[] freqValues =
                    com.micatechnologies.minecraft.launcher.game.modpack.ScanFrequency.values();
            java.util.List< String > labels = new java.util.ArrayList<>();
            for ( var f : freqValues ) labels.add( f.displayLabel() );
            defaultScanFrequencyCombo.setItems( javafx.collections.FXCollections.observableArrayList( labels ) );
            com.micatechnologies.minecraft.launcher.game.modpack.ScanFrequency current =
                    com.micatechnologies.minecraft.launcher.config.ConfigManager.getDefaultScanFrequency();
            defaultScanFrequencyCombo.selectItem( current.displayLabel() );
            defaultScanFrequencyCombo.setOnAction( e -> {
                String selected = defaultScanFrequencyCombo.getSelectedItem();
                if ( selected == null ) return;
                for ( var f : freqValues ) {
                    if ( f.displayLabel().equals( selected ) ) {
                        com.micatechnologies.minecraft.launcher.config.ConfigManager
                                .setDefaultScanFrequency( f );
                        break;
                    }
                }
            } );
        }

        // CurseForge API key input. The field deliberately never displays the
        // stored value (the password field would show its existing contents,
        // which means a shoulder-surfer or screen-recording at the Settings
        // screen would leak the key). Instead, the status label below the
        // field tells the user whether a key is already configured, and
        // typing a new value + clicking Save replaces it. Clear wipes the
        // stored value without exposing it.
        if ( curseForgeApiKeyField != null && curseForgeApiKeySaveBtn != null
                && curseForgeApiKeyClearBtn != null && curseForgeApiKeyStatusLabel != null ) {
            refreshCurseForgeApiKeyStatus();
            curseForgeApiKeySaveBtn.setOnAction( e -> {
                String entered = curseForgeApiKeyField.getText();
                if ( entered == null || entered.isBlank() ) {
                    return;
                }
                com.micatechnologies.minecraft.launcher.config.ConfigManager
                        .setCurseForgeApiKey( entered.trim() );
                curseForgeApiKeyField.clear();
                refreshCurseForgeApiKeyStatus();
                com.micatechnologies.minecraft.launcher.utilities.NotificationManager.success(
                        LocalizationManager.get( "notification.settings.curseforgeKeySaved.title" ),
                        LocalizationManager.get( "notification.settings.curseforgeKeySaved.body" ) );
            } );
            curseForgeApiKeyClearBtn.setOnAction( e -> {
                com.micatechnologies.minecraft.launcher.config.ConfigManager
                        .setCurseForgeApiKey( null );
                curseForgeApiKeyField.clear();
                refreshCurseForgeApiKeyStatus();
            } );
        }

        // Verify-all-game-files button. Synchronously iterates every installed pack and
        // runs a force-FULL verify on each via VerifyAction, with the launch progress
        // GUI driving the per-pack progress. Dispatch happens off the FX thread inside
        // VerifyAction.runForPacks.
        if ( addLauncherToSteamBtn != null ) {
            addLauncherToSteamBtn.setOnAction(
                    e -> SteamEntryFlow.addLauncher( MCLauncherGuiController.getTopStageOrNull() ) );
        }
        if ( verifyAllGameFilesBtn != null ) {
            verifyAllGameFilesBtn.setOnAction( e -> {
                java.util.List< com.micatechnologies.minecraft.launcher.game.modpack.GameModPack > installed =
                        com.micatechnologies.minecraft.launcher.game.modpack.GameModPackManager
                                .getInstalledModPacks();
                if ( installed == null || installed.isEmpty() ) {
                    com.micatechnologies.minecraft.launcher.utilities.NotificationManager.info(
                            LocalizationManager.get( "notification.settings.nothingToVerify.title" ),
                            LocalizationManager.get( "notification.settings.nothingToVerify.body" ) );
                    return;
                }
                com.micatechnologies.minecraft.launcher.utilities.VerifyAction.runForPacks(
                        installed );
            } );
        }

        // Wire up sidebar navigation buttons. The visual order here must
        // match the ScrollPane order inside settingsContent — showCategory
        // looks up navButtons[index] to apply the "selected" style.
        navButtons = new MFXButton[]{ navAccount, navGame, navAppearance, navAdvanced, navNetwork, navSecurity, navSystem, navDiscord, navRgb, navAbout };
        navAccount.setOnAction( e -> showCategory( 0 ) );
        navGame.setOnAction( e -> showCategory( 1 ) );
        navAppearance.setOnAction( e -> showCategory( 2 ) );
        navAdvanced.setOnAction( e -> showCategory( 3 ) );
        navNetwork.setOnAction( e -> showCategory( 4 ) );
        navSecurity.setOnAction( e -> showCategory( 5 ) );
        navSystem.setOnAction( e -> showCategory( 6 ) );
        navDiscord.setOnAction( e -> showCategory( 7 ) );
        navRgb.setOnAction( e -> showCategory( 8 ) );
        navAbout.setOnAction( e -> showCategory( 9 ) );

        SettingsNavTile.decorateSidebar( navButtons );
        SettingsGroups.install( rootPane );

        setupAboutTab();
        setupRgbTab();

        // Populate account tab
        setupAccountTab();

        // Show Account category by default
        showCategory( 0 );
    }

    /**
     * Switches the visible settings category pane to the one at the given index and updates the nav button selection
     * state.
     *
     * @param index the zero-based category index (0=Account, 1=Game, 2=Appearance, 3=Advanced, 4=Network, 5=Security,
     *              6=System, 7=Discord, 8=RGB, 9=About)
     *
     * @since 3.0
     */
    void showCategory( int index )
    {
        ObservableList< Node > children = settingsContent.getChildren();
        for ( int i = 0; i < children.size(); i++ ) {
            boolean active = ( i == index );
            boolean wasHidden = !children.get( i ).isVisible();
            children.get( i ).setVisible( active );
            children.get( i ).setManaged( active );
            if ( active && wasHidden ) {
                Motion.fadeThrough( children.get( i ) );
            }
        }
        for ( MFXButton btn : navButtons ) {
            btn.getStyleClass().remove( "selected" );
        }
        if ( index >= 0 && index < navButtons.length ) {
            navButtons[index].getStyleClass().add( "selected" );
        }
    }

    /**
     * Populates the Account settings tab with player info, helpful links, and a confirmed logout button.
     *
     * @since 3.0
     */
    /**
     * Updates the CurseForge API key status label to reflect what's currently
     * stored in config. We never display the actual key value — the label
     * just shows "configured" vs "not set" so a shoulder-surfer at the
     * Settings screen can't read off the credential.
     */
    private void refreshCurseForgeApiKeyStatus()
    {
        if ( curseForgeApiKeyStatusLabel == null ) return;
        boolean configured = com.micatechnologies.minecraft.launcher.config.ConfigManager
                .hasCurseForgeApiKey();
        if ( configured ) {
            curseForgeApiKeyStatusLabel.setText(
                    LocalizationManager.get( "settings.curseforge.keyConfigured" ) );
        }
        else {
            curseForgeApiKeyStatusLabel.setText(
                    LocalizationManager.get( "settings.curseforge.keyNotConfigured" ) );
        }
    }

    /**
     * Populates the Account settings tab: the default account at the top, the helpful links,
     * and the list of every signed-in account with its actions (make default, sign in again,
     * sign out). Everything here takes effect immediately; nothing restarts the launcher unless
     * the last account is signed out, which lands on the login screen.
     *
     * <p>The tab follows the account manager: a switch from the header menu, a finished
     * refresh or a newly added account repaints it in place.</p>
     *
     * @since 3.0
     */
    private void setupAccountTab()
    {
        // Helpful links
        minecraftNetBtn.setOnAction( e -> SystemUtilities.spawnNewTask( () -> {
            try {
                java.awt.Desktop.getDesktop().browse( java.net.URI.create( "https://www.minecraft.net/en-us/profile" ) );
            }
            catch ( IOException ex ) {
                Logger.logError( LocalizationManager.get( "log.settings.openBrowserFailed" ) );
                Logger.logThrowable( ex );
            }
        } ) );
        msAccountBtn.setOnAction( e -> SystemUtilities.spawnNewTask( () -> {
            try {
                java.awt.Desktop.getDesktop().browse( java.net.URI.create( "https://account.microsoft.com/" ) );
            }
            catch ( IOException ex ) {
                Logger.logError( LocalizationManager.get( "log.settings.openBrowserFailed" ) );
                Logger.logThrowable( ex );
            }
        } ) );

        // "Sign out" signs the default account out; another account, if any, takes over.
        logoutBtn.setOnAction( e -> {
            var user = MCLauncherAuthManager.getLoggedInUser();
            if ( user != null ) {
                confirmSignOut( user.uuid(), user.name() );
            }
        } );

        addAccountBtn.setOnAction( e -> AddAccountDialog.show( stage ) );

        MCLauncherAuthManager.accounts().addListener( accountListener );
        refreshAccountTab();
    }

    /** Repaints the Account tab when accounts change; removed in {@link #cleanup()}. */
    private final Runnable accountListener = () -> javafx.application.Platform.runLater( this::refreshAccountTab );

    /** Shows the default account in the profile card and rebuilds the accounts list. */
    private void refreshAccountTab()
    {
        var user = MCLauncherAuthManager.getLoggedInUser();
        accountNameLabel.setText( user == null ? "" : user.name() );
        accountUuidLabel.setText( user == null ? "" : LocalizationManager.format( "settings.accountUuidLabel", user.uuid() ) );
        accountAvatar.setImage( user == null ? null : AvatarImages.get( user.uuid() ) );
        rebuildSavedAccountsList();
    }

    /**
     * Renders one row per signed-in account: avatar, name, status, and the actions the row
     * offers (see {@link AccountListModel}).
     */
    private void rebuildSavedAccountsList() {
        if ( savedAccountsList == null ) return;
        savedAccountsList.getChildren().clear();
        for ( AccountListModel.Row row : AccountListModel.rows( MCLauncherAuthManager.accounts().accounts() ) ) {
            javafx.scene.layout.HBox line = new javafx.scene.layout.HBox( 10 );
            line.setAlignment( javafx.geometry.Pos.CENTER_LEFT );
            line.getStyleClass().add( "accountRow" );

            javafx.scene.image.ImageView av = new javafx.scene.image.ImageView( AvatarImages.get( row.uuid() ) );
            av.setFitWidth( 32 );
            av.setFitHeight( 32 );
            av.setPreserveRatio( true );
            av.setClip( new javafx.scene.shape.Circle( 16, 16, 16 ) );

            Label nameLbl = new Label( row.name() );
            nameLbl.getStyleClass().add( "type-weight-bold" );
            String status = LocalizationManager.get( row.statusKey() );
            if ( row.sessionOnly() ) {
                status = LocalizationManager.format( "account.status.withSessionOnly", status );
            }
            Label statusLbl = new Label( status );
            statusLbl.getStyleClass().add( row.needsSignIn() ? "accountStatusWarning" : "muted" );
            javafx.scene.layout.VBox info = new javafx.scene.layout.VBox( 2, nameLbl, statusLbl );
            javafx.scene.layout.HBox.setHgrow( info, javafx.scene.layout.Priority.ALWAYS );
            line.getChildren().addAll( av, info );

            if ( row.needsSignIn() ) {
                MFXButton again = new MFXButton( LocalizationManager.get( "settings.accounts.signInAgain" ) );
                again.setPrefHeight( 28 );
                again.getStyleClass().add( "primary" );
                again.setOnAction( e -> AddAccountDialog.show( stage ) );
                line.getChildren().add( again );
            }
            if ( row.canMakeDefault() ) {
                MFXButton makeDefault = new MFXButton( LocalizationManager.get( "settings.accounts.makeDefault" ) );
                makeDefault.setPrefHeight( 28 );
                makeDefault.setOnAction( e -> SystemUtilities.spawnNewTask(
                        () -> MCLauncherAuthManager.accounts().setDefault( row.uuid() ) ) );
                line.getChildren().add( makeDefault );
            }
            MFXButton signOut = new MFXButton( LocalizationManager.get( "settings.accounts.signOut" ) );
            signOut.setPrefHeight( 28 );
            signOut.getStyleClass().add( "dangerZone" );
            signOut.setOnAction( e -> confirmSignOut( row.uuid(), row.name() ) );
            line.getChildren().add( signOut );

            savedAccountsList.getChildren().add( line );
        }
    }

    /**
     * Asks before signing an account out, then forgets it. Signing out the only account
     * restarts into the login screen; otherwise the next most recently used account takes
     * over as the default and the screen updates in place.
     *
     * @param uuid the account to sign out
     * @param name its display name, for the prompt
     */
    private void confirmSignOut( String uuid, String name )
    {
        SystemUtilities.spawnNewTask( () -> {
            int response = GUIUtilities.showQuestionMessage(
                    LocalizationManager.get( "settings.accounts.confirmSignOut.title" ),
                    LocalizationManager.format( "settings.accounts.confirmSignOut.header", name ),
                    LocalizationManager.get( "settings.accounts.confirmSignOut.body" ),
                    LocalizationManager.get( "settings.accounts.signOut" ),
                    LocalizationManager.get( "dialog.button.cancel" ), stage );
            if ( response != 1 ) {
                return;
            }
            // Signing out the last account restarts the launcher; ask first while games run,
            // before anything is removed, so Cancel leaves everything as it was.
            boolean lastAccount = MCLauncherAuthManager.accounts().accounts().size() <= 1;
            if ( lastAccount && !MCLauncherGuiController.confirmRestartWhileGamesRun() ) {
                return;
            }
            MCLauncherAuthManager.accounts().remove( uuid );
            if ( MCLauncherAuthManager.accounts().accounts().isEmpty() ) {
                // restartApp moves off this background worker itself.
                LauncherCore.restartApp();
            }
        } );
    }

    /**
     * Populates the About / Attributions tab. Sets the version label and wires the two action
     * buttons (Visit Website + View Source). The trademark notice and open-source acknowledgments
     * are static text in the FXML — no controller wiring needed.
     */
    private void setupAboutTab()
    {
        if ( aboutVersionLabel != null ) {
            aboutVersionLabel.setText( LocalizationManager.format( "settings.aboutVersionLabel", LauncherConstants.LAUNCHER_APPLICATION_VERSION ) );
        }
        if ( launcherUpdateCheckBox != null ) {
            launcherUpdateCheckBox.setSelected( ConfigManager.getLauncherUpdateCheckEnabled() );
            launcherUpdateCheckBox.selectedProperty().addListener(
                    ( obs, oldV, newV ) -> ConfigManager.setLauncherUpdateCheckEnabled( newV ) );
        }
        if ( aboutWebsiteBtn != null ) {
            aboutWebsiteBtn.setOnAction( e -> SystemUtilities.spawnNewTask( () -> {
                try {
                    java.awt.Desktop.getDesktop().browse(
                            java.net.URI.create( "https://micatechnologies.com" ) );
                }
                catch ( Exception ex ) {
                    Logger.logWarningSilent( LocalizationManager.format( "log.settings.openWebsiteFailed", ex.getMessage() ) );
                }
            } ) );
        }
        if ( aboutSourceBtn != null ) {
            aboutSourceBtn.setOnAction( e -> SystemUtilities.spawnNewTask( () -> {
                try {
                    java.awt.Desktop.getDesktop().browse(
                            java.net.URI.create( "https://github.com/MicaTechnologies/Mica-Minecraft-Launcher" ) );
                }
                catch ( Exception ex ) {
                    Logger.logWarningSilent( LocalizationManager.format( "log.settings.openSourceRepoFailed", ex.getMessage() ) );
                }
            } ) );
        }
    }

    /**
     * Populates the RGB Lighting tab. Binds the master enable toggle, the
     * backend combo, the in-game-effect toggles, and the test button to
     * the underlying {@code rgb*} config keys + the {@link com.micatechnologies.minecraft.launcher.rgb.RgbController}
     * singleton.
     *
     * <p>Backend changes are applied immediately: flipping the master
     * toggle or picking a different backend stops the current
     * controller and restarts on the new choice. The status chip is
     * refreshed on every change so users get instant feedback (e.g.
     * "Connected: OpenRGB" → "Not detected" when the OpenRGB server
     * isn't running).</p>
     *
     * <p>All control wiring is null-guarded — if the FXML hasn't been
     * updated to include the RGB pane fields (e.g. running against an
     * older FXML in dev), the method silently no-ops on the missing
     * controls rather than NPE'ing the whole settings GUI.</p>
     */
    private void setupRgbTab()
    {
        // Backend combo first — populated before the toggles so when we
        // wire the enable toggle below, applying the current backend
        // picks the right combo entry.
        //
        // Listener idempotency note: MFXComboBox.selectItem defers its
        // ActionEvent firing to the next FX pulse, so even though we
        // call setOnAction AFTER selectItem, the lambda still gets
        // invoked once at startup with the same value selectItem just
        // set. Razer Chroma's session model breaks if we open / close
        // sessions in rapid succession (Synapse silently drops the
        // most recent one), so every spurious "the value didn't really
        // change" restart was producing a connection-refused state on
        // the user's actual Test Connection click. The no-op guard
        // below compares against the persisted config value rather than
        // trusting the event-firing order.
        if ( rgbBackendCombo != null ) {
            // Items follow RGB_BACKEND_TOKENS order; selections map back by index.
            javafx.collections.ObservableList< String > rgbLabels = javafx.collections.FXCollections.observableArrayList();
            for ( String token : RGB_BACKEND_TOKENS ) {
                rgbLabels.add( labelForBackend( token ) );
            }
            rgbBackendCombo.setItems( rgbLabels );
            rgbBackendCombo.selectIndex( rgbBackendIndex( ConfigManager.getRgbBackend() ) );
            rgbBackendCombo.setOnAction( e -> {
                String newBackend = backendForIndex( rgbBackendCombo.getSelectedIndex() );
                if ( newBackend.equals( ConfigManager.getRgbBackend() ) ) {
                    return; // value didn't actually change — don't churn the controller
                }
                ConfigManager.setRgbBackend( newBackend );
                refreshAutoToggleVisibility();
                restartRgbController();
            } );
        }

        if ( rgbEnableToggle != null ) {
            rgbEnableToggle.setSelected( ConfigManager.getRgbEnable() );
            rgbEnableToggle.selectedProperty().addListener( ( obs, oldV, newV ) -> {
                if ( newV == null || newV == ConfigManager.getRgbEnable() ) {
                    return; // no real change — guard against spurious property fires
                }
                ConfigManager.setRgbEnable( newV );
                refreshAutoToggleVisibility();
                restartRgbController();
            } );
        }

        if ( rgbMenuEffectToggle != null ) {
            rgbMenuEffectToggle.setSelected( ConfigManager.getRgbMenuEffectEnable() );
            rgbMenuEffectToggle.selectedProperty().addListener( ( obs, oldV, newV ) -> {
                ConfigManager.setRgbMenuEffectEnable( newV );
                // Repaint immediately so the user sees the effect of
                // the toggle without having to leave/re-enter Settings.
                com.micatechnologies.minecraft.launcher.rgb.RgbIntegration.onMenu();
            } );
        }

        if ( rgbEffectStyleSelection != null ) {
            // Display names map to stable config-value identifiers.
            // LinkedHashMap so iteration order matches the order shown
            // in the dropdown.
            java.util.LinkedHashMap< String, String > styleDisplay = new java.util.LinkedHashMap<>();
            styleDisplay.put( "Solid",   ConfigConstants.RGB_EFFECT_STYLE_SOLID );
            styleDisplay.put( "Breathe", ConfigConstants.RGB_EFFECT_STYLE_BREATHE );
            styleDisplay.put( "Pulse",   ConfigConstants.RGB_EFFECT_STYLE_PULSE );
            styleDisplay.put( "Cycle",   ConfigConstants.RGB_EFFECT_STYLE_CYCLE );
            styleDisplay.put( "Rainbow", ConfigConstants.RGB_EFFECT_STYLE_RAINBOW );

            rgbEffectStyleSelection.getItems().clear();
            rgbEffectStyleSelection.getItems().addAll( styleDisplay.keySet() );

            String currentValue = ConfigManager.getRgbEffectStyle();
            for ( var entry : styleDisplay.entrySet() ) {
                if ( entry.getValue().equals( currentValue ) ) {
                    rgbEffectStyleSelection.selectItem( entry.getKey() );
                    break;
                }
            }

            rgbEffectStyleSelection.selectedItemProperty().addListener( ( obs, oldV, newV ) -> {
                if ( newV == null ) return;
                String value = styleDisplay.get( newV );
                if ( value == null ) return;
                ConfigManager.setRgbEffectStyle( value );
                // Immediate repaint so the user sees the new style
                // without leaving Settings.
                com.micatechnologies.minecraft.launcher.rgb.RgbIntegration.onMenu();
            } );
        }

        if ( rgbUsePackColorsToggle != null ) {
            rgbUsePackColorsToggle.setSelected( ConfigManager.getRgbUsePackColors() );
            rgbUsePackColorsToggle.selectedProperty().addListener(
                    ( obs, oldV, newV ) -> ConfigManager.setRgbUsePackColors( newV ) );
        }

        if ( rgbHighlightKeysToggle != null ) {
            rgbHighlightKeysToggle.setSelected( ConfigManager.getRgbHighlightKeys() );
            rgbHighlightKeysToggle.selectedProperty().addListener(
                    ( obs, oldV, newV ) -> ConfigManager.setRgbHighlightKeys( newV ) );
        }

        // Per-backend Auto-mode integration toggles. Each one persists
        // its own enable flag and triggers a restart so the controller
        // immediately picks up the new active set. Same idempotency
        // guard as the master toggle — comparing against the persisted
        // value rather than oldV catches spurious property fires (the
        // pattern that previously caused Razer Synapse session churn).
        wireBackendToggle( rgbEnableOpenRgbToggle,
                ConfigManager.getRgbEnableOpenRgb(), ConfigManager::setRgbEnableOpenRgb,
                ConfigManager::getRgbEnableOpenRgb );
        wireBackendToggle( rgbEnableChromaNativeToggle,
                ConfigManager.getRgbEnableChromaNative(), ConfigManager::setRgbEnableChromaNative,
                ConfigManager::getRgbEnableChromaNative );
        wireBackendToggle( rgbEnableChromaRestToggle,
                ConfigManager.getRgbEnableChromaRest(), ConfigManager::setRgbEnableChromaRest,
                ConfigManager::getRgbEnableChromaRest );
        wireBackendToggle( rgbEnableWindowsDlToggle,
                ConfigManager.getRgbEnableWindowsDl(), ConfigManager::setRgbEnableWindowsDl,
                ConfigManager::getRgbEnableWindowsDl );
        wireBackendToggle( rgbEnableCorsairToggle,
                ConfigManager.getRgbEnableCorsair(), ConfigManager::setRgbEnableCorsair,
                ConfigManager::getRgbEnableCorsair );
        wireBackendToggle( rgbEnableAsusAuraToggle,
                ConfigManager.getRgbEnableAsusAura(), ConfigManager::setRgbEnableAsusAura,
                ConfigManager::getRgbEnableAsusAura );

        if ( rgbTestBtn != null ) {
            rgbTestBtn.setOnAction( e -> runRgbConnectionTest() );
        }

        refreshAutoToggleVisibility();
        refreshRgbStatusChip();
    }

    /** Wire one of the per-backend Auto-mode toggles. The supplied
     *  getter is consulted at event-fire time (not capture time) so
     *  the idempotency check sees the current persisted value rather
     *  than a stale snapshot. */
    private void wireBackendToggle( io.github.palexdev.materialfx.controls.MFXToggleButton toggle,
                                    boolean initialValue,
                                    java.util.function.Consumer< Boolean > setter,
                                    java.util.function.BooleanSupplier currentGetter )
    {
        if ( toggle == null ) return;
        toggle.setSelected( initialValue );
        toggle.selectedProperty().addListener( ( obs, oldV, newV ) -> {
            if ( newV == null || newV == currentGetter.getAsBoolean() ) {
                return; // no real change — guard against spurious property fires
            }
            setter.accept( newV );
            restartRgbController();
        } );
    }

    /** Auto-mode toggles are only meaningful when the backend choice is
     *  Auto — in Manual mode the user has explicitly picked one backend,
     *  so the integration filter doesn't apply. Hide them rather than
     *  disable so the section doesn't compete for attention. */
    private void refreshAutoToggleVisibility()
    {
        boolean isAuto = com.micatechnologies.minecraft.launcher.consts.ConfigConstants
                .RGB_BACKEND_AUTO.equals( ConfigManager.getRgbBackend() );
        boolean enabled = ConfigManager.getRgbEnable();
        boolean show = isAuto && enabled;
        if ( rgbAutoToggleHeader != null ) {
            rgbAutoToggleHeader.setVisible( show );
            rgbAutoToggleHeader.setManaged( show );
        }
        if ( rgbAutoToggleBox != null ) {
            rgbAutoToggleBox.setVisible( show );
            rgbAutoToggleBox.setManaged( show );
        }
    }

    /** Config tokens for the RGB backend dropdown, in display order. The dropdown's
     *  item {@code i} is {@code labelForBackend(RGB_BACKEND_TOKENS[i])}. */
    private static final String[] RGB_BACKEND_TOKENS = {
            com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_AUTO,
            com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_OPENRGB,
            com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_CHROMA_NATIVE,
            com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_CHROMA,
            com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_WINDOWS_DL,
            com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_CORSAIR,
            com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_ASUS_AURA,
            com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_NONE };

    /** Maps the config-stored backend identifier to the user-facing
     *  combo label. Product names stay as-is; "Auto" and "None" are localized.
     *  Defaults to the Auto label for unknown values. */
    private static String labelForBackend( String backend )
    {
        return switch ( backend == null ? "" : backend ) {
            case com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_OPENRGB       -> "OpenRGB";
            case com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_CHROMA_NATIVE -> "Razer Chroma (Native)";
            case com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_CHROMA        -> "Razer Chroma (REST)";
            case com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_WINDOWS_DL    -> "Windows Dynamic Lighting";
            case com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_CORSAIR       -> "Corsair iCUE";
            case com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_ASUS_AURA     -> "ASUS Aura";
            case com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_NONE          ->
                    LocalizationManager.get( "settings.rgb.backend.none" );
            default -> LocalizationManager.get( "settings.rgb.backend.auto" );
        };
    }

    /** Dropdown index of a config backend token; unknown tokens select Auto (index 0). */
    static int rgbBackendIndex( String backend )
    {
        for ( int i = 0; i < RGB_BACKEND_TOKENS.length; i++ ) {
            if ( RGB_BACKEND_TOKENS[ i ].equals( backend ) ) {
                return i;
            }
        }
        return 0;
    }

    /** Config backend token for a dropdown index; anything out of range is Auto. */
    static String backendForIndex( int index )
    {
        return index >= 0 && index < RGB_BACKEND_TOKENS.length
               ? RGB_BACKEND_TOKENS[ index ]
               : com.micatechnologies.minecraft.launcher.consts.ConfigConstants.RGB_BACKEND_AUTO;
    }

    /** Localized, human-readable label for an image-cycle interval token (e.g.
     *  {@code "30s"} → "30 seconds", {@code "never"} → "Never (use first)"). Keys
     *  live in the base bundle and fall back to English in untranslated locales. */
    private static String cycleIntervalLabel( String token )
    {
        return switch ( token == null ? "" : token ) {
            case "5s"  -> LocalizationManager.format( "settings.cycle.seconds", 5 );
            case "15s" -> LocalizationManager.format( "settings.cycle.seconds", 15 );
            case "30s" -> LocalizationManager.format( "settings.cycle.seconds", 30 );
            case "1m"  -> LocalizationManager.get( "settings.cycle.minute" );
            case "5m"  -> LocalizationManager.format( "settings.cycle.minutes", 5 );
            case "15m" -> LocalizationManager.format( "settings.cycle.minutes", 15 );
            case "30m" -> LocalizationManager.format( "settings.cycle.minutes", 30 );
            case "1h"  -> LocalizationManager.get( "settings.cycle.hour" );
            case "6h"  -> LocalizationManager.format( "settings.cycle.hours", 6 );
            case "12h" -> LocalizationManager.format( "settings.cycle.hours", 12 );
            case "1d"  -> LocalizationManager.get( "settings.cycle.daily" );
            case "7d"  -> LocalizationManager.get( "settings.cycle.weekly" );
            case "never" -> LocalizationManager.get( "settings.cycle.never" );
            default -> token;
        };
    }

    /** Stops the RgbController and restarts it with whatever the current
     *  config says — used when the user toggles the master enable or
     *  picks a different backend. Off the FX thread because the backend
     *  start() may do socket I/O which we don't want to block GUI updates
     *  on. */
    private void restartRgbController()
    {
        SystemUtilities.spawnNewTask( () -> {
            try {
                com.micatechnologies.minecraft.launcher.rgb.RgbController controller =
                        com.micatechnologies.minecraft.launcher.rgb.RgbController.getInstance();
                controller.stop();
                if ( ConfigManager.getRgbEnable() ) {
                    controller.start(
                            com.micatechnologies.minecraft.launcher.rgb.RgbBackendRegistry
                                    .resolveBackendsFromConfig() );
                }
            }
            catch ( Throwable t ) {
                Logger.logWarningSilent( LocalizationManager.get( "log.settings.rgbRestartThrew" ), t );
            }
            GUIUtilities.JFXPlatformRun( this::refreshRgbStatusChip );
        } );
    }

    /** Recomputes and re-applies the RGB status chip text + style. Safe
     *  to call from any thread; FX work is dispatched.
     *
     *  <p>For multi-backend sessions the chip shows the aggregate: one
     *  backend connected reads "Connected: OpenRGB"; multiple reads
     *  "Connected: OpenRGB +1" with the count of additional active
     *  backends. The chip style escalates to the worst per-backend
     *  health so any single backend going DEGRADED/DEAD surfaces
     *  visibly in the compact view.</p>
     */
    private void refreshRgbStatusChip()
    {
        if ( rgbStatusChip == null ) return;
        GUIUtilities.JFXPlatformRun( () -> {
            com.micatechnologies.minecraft.launcher.rgb.RgbController.Status s =
                    com.micatechnologies.minecraft.launcher.rgb.RgbController.getInstance().status();
            String text;
            String styleSuffix;
            if ( !ConfigManager.getRgbEnable() ) {
                text = LocalizationManager.get( "settings.rgb.status.disabled" );
                styleSuffix = ""; // base muted chip
            }
            else if ( !s.running() || s.backends().isEmpty() ) {
                text = LocalizationManager.get( "settings.rgb.status.notDetected" );
                styleSuffix = "-warn";
            }
            else {
                String label = s.primaryName();
                int extra = s.backends().size() - 1;
                if ( extra > 0 ) {
                    label = label + " +" + extra;
                }
                com.micatechnologies.minecraft.launcher.rgb.RgbBackendHealth.State worst = s.worstHealth();
                text = switch ( worst ) {
                    case HEALTHY  -> LocalizationManager.format( "settings.rgb.status.connected", label );
                    case DEGRADED -> LocalizationManager.format( "settings.rgb.status.degraded", label );
                    case DEAD     -> LocalizationManager.format( "settings.rgb.status.unavailable", label );
                };
                styleSuffix = switch ( worst ) {
                    case HEALTHY  -> "-success";
                    case DEGRADED -> "-warn";
                    case DEAD     -> "-danger";
                };
            }
            rgbStatusChip.setText( text );
            rgbStatusChip.getStyleClass().removeIf( c -> c.startsWith( "stat-chip-" ) );
            if ( !styleSuffix.isEmpty() ) {
                rgbStatusChip.getStyleClass().add( "stat-chip" + styleSuffix );
            }
        } );
    }

    /** Flashes solid magenta (255, 0, 255) on every connected device
     *  for ~2 seconds, then restores whatever effect was active. Lets
     *  the user confirm the backend is reaching their keyboard before
     *  relying on it during a launch. Magenta is used (rather than the
     *  theme accent) so the flash reads as a deliberate signal regardless
     *  of which theme is active. */
    private void runRgbConnectionTest()
    {
        SystemUtilities.spawnNewTask( () -> {
            try {
                com.micatechnologies.minecraft.launcher.rgb.RgbController controller =
                        com.micatechnologies.minecraft.launcher.rgb.RgbController.getInstance();
                // Make sure the controller is running before the test — if
                // the user toggled enable on but hasn't navigated away from
                // settings since, the restart task may still be in flight.
                if ( !ConfigManager.getRgbEnable() ) {
                    com.micatechnologies.minecraft.launcher.utilities.NotificationManager.warn(
                            LocalizationManager.get( "notification.settings.rgbDisabled.title" ),
                            LocalizationManager.get( "notification.settings.rgbDisabled.body" ) );
                    return;
                }
                com.micatechnologies.minecraft.launcher.rgb.RgbEffect prior = controller.activeEffect();
                // Picking a fixed magenta so the test reads as a deliberate
                // signal — using the launcher theme's accent color would
                // produce a different result per theme and the user might
                // miss whether it actually fired.
                com.micatechnologies.minecraft.launcher.rgb.effects.SolidEffect test =
                        new com.micatechnologies.minecraft.launcher.rgb.effects.SolidEffect(
                                "Connection Test",
                                new com.micatechnologies.minecraft.launcher.rgb.RgbColor( 255, 0, 255 ) );
                controller.setEffect( test );
                Thread.sleep( 2_000L );
                controller.setEffect( prior ); // restore (null = stop)
            }
            catch ( InterruptedException ie ) {
                Thread.currentThread().interrupt();
            }
            catch ( Throwable t ) {
                Logger.logWarningSilent( LocalizationManager.get( "log.settings.rgbTestThrew" ), t );
            }
            GUIUtilities.JFXPlatformRun( this::refreshRgbStatusChip );
        } );
    }

    /**
     * Scans the user-selected folder for any infections identified by the {@link me.cortex.jarscanner.Detector} class.
     *
     * @throws ModpackException     if any infections are found
     * @throws IOException          if any I/O errors occur while scanning
     * @throws InterruptedException if the current thread is interrupted while scanning
     */
    public void scanSelectedFolder() throws ModpackException, IOException, InterruptedException {
        int halfCoreCount = Runtime.getRuntime().availableProcessors() / 2;
        int scanCoreCount = Math.max( 1, halfCoreCount );
        boolean emitWalkErrors = true;
        Function< String, String > logOutput = ( out ) -> {
            String processedOut = out.replace( Constants.ANSI_RED, "" )
                                     .replace( Constants.ANSI_GREEN, "" )
                                     .replace( Constants.ANSI_WHITE, "" )
                                     .replace( Constants.ANSI_RESET, "" );
            GUIUtilities.JFXPlatformRun( () -> scanOutputLabel.setText( processedOut ) );
            return out;
        };
        Function< Progress, Progress > progressOutput = ( progress ) -> {
            if (progress.getTotalFiles() <= 0.0){
                GUIUtilities.JFXPlatformRun( () -> scanProgressBar.setProgress( ProgressIndicator.INDETERMINATE_PROGRESS ) );
            } else{
                final double currentProgress = progress.getFilesProcessed() / progress.getTotalFiles();
                GUIUtilities.JFXPlatformRun( () -> scanProgressBar.setProgress( currentProgress ) );
            }
            return progress;
        };
        Results scanResults;
        try {
            scanResults = Main.run( scanCoreCount, scanFolder.toPath(), emitWalkErrors, new ArrayList<>(),
                                    logOutput, progressOutput );
        }
        catch ( InterruptedException e ) {
            if ( !scanningCanceled ) {
                throw e;
            }
            logOutput.apply( LocalizationManager.get( "settings.scan.canceled" ) );
            scanningCanceled = false;
            return;
        }

        // Layer the supplemental heuristics on top so the user-triggered scan
        // surfaces the same broader findings the per-launch scan does. Counted
        // separately in the output line so "Stage 1 / Stage 2 / Supplemental"
        // reads as three independent signals.
        int supplementalHigh = 0;
        int supplementalMedium = 0;
        try {
            List< com.micatechnologies.minecraft.launcher.security.SupplementalScanner.Finding > extras =
                    com.micatechnologies.minecraft.launcher.security.SupplementalScanner.scanFolder(
                            scanFolder.toPath(), new ArrayList<>(), scanCoreCount );
            for ( var f : extras ) {
                if ( f.severity()
                        == com.micatechnologies.minecraft.launcher.security.SupplementalScanner.Severity.HIGH ) {
                    supplementalHigh++;
                }
                else {
                    supplementalMedium++;
                }
                logOutput.apply( LocalizationManager.format( "settings.scan.supplemental", f ) );
            }
        }
        catch ( IOException e ) {
            logOutput.apply( LocalizationManager.format( "settings.scan.supplementalIoError", e.getMessage() ) );
        }

        int stage1 = scanResults.getStage1Detections() == null ? 0 : scanResults.getStage1Detections().size();
        int stage2 = scanResults.getStage2Detections() == null ? 0 : scanResults.getStage2Detections().size();
        int total = stage1 + stage2 + supplementalHigh + supplementalMedium;
        if ( total > 0 ) {
            logOutput.apply( LocalizationManager.format( "settings.scan.infectionsFound",
                                     stage1, stage2, supplementalHigh, supplementalMedium ) );
        }
        else if ( scanningCanceled ) {
            logOutput.apply( LocalizationManager.get( "settings.scan.canceled" ) );
            scanningCanceled = false;
        }
        else {
            logOutput.apply( LocalizationManager.get( "settings.scan.noInfections" ) );
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>This implementation runs the post-show wiring that must wait until the scene graph exists:
     * installs smooth-scroll on every tab's {@code ScrollPane}, selects the current theme in the
     * dropdown (case-insensitively), installs tooltips on the controls, wires the navbar help button,
     * applies the offline indicator, and registers the global keyboard shortcuts.</p>
     */
    @Override
    void afterShow() {
        // Wire smooth-scroll on every tab's inner ScrollPane so wheel scrolling
        // in settings feels the same as the modpack list / library / help WebView
        // instead of JavaFX's default discrete-tick behavior. Using lookupAll
        // on the JavaFX-supplied .scroll-pane CSS class catches all nine tab
        // panes (and any future ones added to the FXML) without forcing the
        // controller to inject each by fx:id.
        for ( javafx.scene.Node node : rootPane.lookupAll( ".scroll-pane" ) ) {
            if ( node instanceof javafx.scene.control.ScrollPane sp ) {
                SmoothScroll.install( sp );
            }
        }

        // Select current theme in dropdown. Match case-insensitively against the canonical
        // ALLOWED_THEMES list so themes with mixed-case display names (e.g. "Native (Mica)")
        // survive a round-trip through config without being mangled by single-word
        // capitalization normalization. The previous logic always reset such themes to
        // Automatic on every launch because StringUtils.capitalize lowercased everything
        // past the first character.
        String currentConfigTheme = ConfigManager.getTheme();
        String safeCurrentConfigTheme = ConfigConstants.ALLOWED_THEMES.stream()
                .filter( t -> t.equalsIgnoreCase( currentConfigTheme ) )
                .findFirst()
                .orElse( null );

        if ( safeCurrentConfigTheme == null ) {
            safeCurrentConfigTheme = ConfigConstants.THEME_AUTOMATIC;
            ConfigManager.setTheme( ConfigConstants.THEME_AUTOMATIC );
        }

        themeSelection.selectItem( safeCurrentConfigTheme );
        themeSelection.getSelectionModel().selectItem( safeCurrentConfigTheme );

        // Install tooltips on all settings controls
        TooltipManager.install( minRamGb, LocalizationManager.get( "tooltip.settings.minRam" ) );
        TooltipManager.install( maxRamGb, LocalizationManager.get( "tooltip.settings.maxRam" ) );
        TooltipManager.install( debugCheckBox, LocalizationManager.get( "tooltip.settings.debug" ) );
        TooltipManager.install( windowResizeCheckBox,
                LocalizationManager.get( "tooltip.settings.windowResize" ) );
        TooltipManager.install( discordCheckBox, LocalizationManager.get( "tooltip.settings.discord" ) );
        TooltipManager.install( discordInvitesCheckBox,
                LocalizationManager.get( "tooltip.settings.discordInvites" ) );
        TooltipManager.install( enhancedLoggingCheckBox,
                LocalizationManager.get( "tooltip.settings.enhancedLogging" ) );
        TooltipManager.install( inGameConsoleCheckBox,
                LocalizationManager.get( "tooltip.settings.inGameConsole" ) );
        TooltipManager.install( batteryThrottleCheckBox,
                LocalizationManager.get( "tooltip.settings.batteryThrottle" ) );
        TooltipManager.install( themeSelection, LocalizationManager.get( "tooltip.settings.theme" ) );
        TooltipManager.install( jvmPresetSelection, LocalizationManager.get( "tooltip.settings.jvmPreset" ) );
        TooltipManager.install( proxyEnableCheckBox,
                LocalizationManager.get( "tooltip.settings.proxyEnable" ) );
        TooltipManager.install( proxyHostField, LocalizationManager.get( "tooltip.settings.proxyHost" ) );
        TooltipManager.install( proxyPortSpinner, LocalizationManager.get( "tooltip.settings.proxyPort" ) );
        TooltipManager.install( proxyTypeSelection, LocalizationManager.get( "tooltip.settings.proxyType" ) );
        TooltipManager.install( resetLauncherBtn,
                LocalizationManager.get( "tooltip.settings.resetLauncher" ) );
        TooltipManager.install( resetRuntimeBtn,
                LocalizationManager.get( "tooltip.settings.resetRuntime" ) );
        TooltipManager.install( exportSettingsBtn,
                LocalizationManager.get( "tooltip.settings.exportSettings" ) );
        TooltipManager.install( importSettingsBtn,
                LocalizationManager.get( "tooltip.settings.importSettings" ) );

        // Navbar help button — same pattern the main menu uses (Label with .helpButton
        // styleClass). MCLauncherGuiWindow.injectHelpButton() detects the navbar entry
        // and skips its corner-overlay fallback. Wire the click handler + tooltip here.
        if ( helpBtn != null ) {
            helpBtn.setOnMouseClicked( e -> MCLauncherHelpWindow.show( getHelpTopic() ) );
            helpBtn.setCursor( javafx.scene.Cursor.HAND );
            TooltipManager.install( helpBtn, LocalizationManager.get( "tooltip.common.help" ) );
        }

        OfflineIndicator.applyTo( offlineLabel );

        // Cross-platform shortcuts: Settings / Browse / Editor / Home / Help.
        KeyboardShortcutManager.installGlobalShortcuts( scene, this::getHelpTopic );
    }

    /**
     * {@inheritDoc}
     *
     * <p>This implementation detaches the two RAM-spinner cross-clamp listeners
     * ({@link #minRamListener} and {@link #maxRamListener}) installed in {@link #setup()},
     * so the spinners and this controller can be garbage-collected once the Settings
     * scene is torn down. Each removal is fully null-guarded because the controller may
     * be cleaned up before its value factories were ever installed.</p>
     */
    @Override
    void cleanup() {
        MCLauncherAuthManager.accounts().removeListener( accountListener );
        if ( minRamGb != null && minRamGb.getValueFactory() != null && minRamListener != null ) {
            minRamGb.getValueFactory().valueProperty().removeListener( minRamListener );
        }
        if ( maxRamGb != null && maxRamGb.getValueFactory() != null && maxRamListener != null ) {
            maxRamGb.getValueFactory().valueProperty().removeListener( maxRamListener );
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>This implementation always returns {@link HelpTopic#SETTINGS}, the help page for the
     * Settings screen. Used both by the navbar help button wired in {@link #afterShow()} and by
     * the global help keyboard shortcut.</p>
     *
     * @return {@link HelpTopic#SETTINGS}
     */
    @Override
    HelpTopic getHelpTopic() { return HelpTopic.SETTINGS; }

    /**
     * Guards navigation from the menu bar, shortcuts, dock or toolbar against silently
     * discarding unsaved settings edits, with the same Save / Return prompt as the screen's
     * own return button. Closing the prompt keeps the user here.
     *
     * @return {@code true} to let the navigation proceed (after optionally saving)
     *
     * @since 2026.10
     */
    @Override
    public boolean confirmNavigateAway() {
        if ( !hasUnsavedChanges() ) {
            return true;
        }
        int response = GUIUtilities.showQuestionMessage(
                LocalizationManager.get( "dialog.settings.unsavedOnReturn.title" ),
                LocalizationManager.get( "dialog.settings.unsavedOnReturn.header" ),
                LocalizationManager.get( "dialog.settings.unsavedOnReturn.body" ),
                LocalizationManager.get( "dialog.settings.unsavedOnReturn.button.save" ),
                LocalizationManager.get( "dialog.settings.unsavedOnReturn.button.return" ),
                stage );
        if ( response == 1 ) {
            // Off the FX thread (see mayNavigateAway), so save synchronously: the navigation
            // that follows must not race the save.
            persistSettings();
            return true;
        }
        return response == 2;
    }

    /**
     * Writes every settings control's current value back to {@link ConfigManager}
     * and applies the immediate, non-restart side effects (theme refresh, proxy
     * reload, stage resizability, RGB repaint). Shared by the Save and Save &amp;
     * Restart buttons so the two paths can never drift.
     *
     * <p>Runs on a background thread (both callers wrap it in
     * {@link SystemUtilities#spawnNewTask}); the few main-thread touches it needs
     * are individually marshalled via {@link GUIUtilities#JFXPlatformRun}. Reading
     * control values off the FX thread matches the long-standing save-handler
     * pattern — nothing mutates these controls concurrently while a save runs.</p>
     *
     * @since 2026.6
     */
    private void persistSettings() {
        // Store min ram to config
        final long minRamMb = ( long ) ( minRamGb.getValue() * 1024 );
        ConfigManager.setMinRam( minRamMb );

        // Store max ram to config
        final long maxRamMb = ( long ) ( maxRamGb.getValue() * 1024 );
        final long previousMaxRamMb = ConfigManager.getMaxRam();
        ConfigManager.setMaxRam( maxRamMb );
        // Allowed, but worth knowing: past ~31 GB the JVM drops compressed object pointers, so
        // a little more heap can mean less usable memory and slower garbage collection. Warn
        // once, when the setting first crosses the line, rather than on every save.
        if ( crossesCompressedOopsLimit( previousMaxRamMb, maxRamMb ) ) {
            com.micatechnologies.minecraft.launcher.utilities.NotificationManager.warn(
                    LocalizationManager.get( "notification.settings.maxRamAboveCompressedOops.title" ),
                    LocalizationManager.get( "notification.settings.maxRamAboveCompressedOops.body" ) );
        }

        // Store debug mode to config
        ConfigManager.setDebugLogging( debugCheckBox.isSelected() );

        // Store Discord RPC enable to config and stop Discord RPC if required
        ConfigManager.setDiscordRpcEnable( discordCheckBox.isSelected() );
        if ( !discordCheckBox.isSelected() ) {
            DiscordRpcUtility.exit();
        }

        // Store Discord invites enable to config
        ConfigManager.setDiscordInvitesEnable( discordInvitesCheckBox.isSelected() );

        // Store resizable windows to config
        ConfigManager.setResizableWindows( windowResizeCheckBox.isSelected() );
        GUIUtilities.JFXPlatformRun( () -> stage.setResizable( ConfigManager.getResizableWindows() ) );

        // Store enhanced logging to config
        ConfigManager.setEnhancedLogging( enhancedLoggingCheckBox.isSelected() );
        ConfigManager.setInGameConsoleEnable( inGameConsoleCheckBox.isSelected() );

        // Console log buffer-size: map selected label back to its
        // preset value via index. Falls through silently when
        // selection is null (initial empty state).
        if ( consoleLogMaxLinesSelection != null
                && consoleLogMaxLinesSelection.getSelectedItem() != null ) {
            int idx = consoleLogMaxLinesSelection.getSelectedIndex();
            if ( idx >= 0 && idx < ConfigConstants.CONSOLE_LOG_MAX_LINES_PRESETS.length ) {
                ConfigManager.setConsoleLogMaxLines(
                        ConfigConstants.CONSOLE_LOG_MAX_LINES_PRESETS[ idx ] );
            }
        }

        // Store battery throttle preference
        ConfigManager.setBatteryThrottleEnable( batteryThrottleCheckBox.isSelected() );

        // Store LWJGL ARM64 patching to config
        ConfigManager.setLwjglArmPatchEnable( lwjglArmPatchCheckBox.isSelected() );

        // Store theme selection
        if ( ConfigConstants.ALLOWED_THEMES.contains( themeSelection.getSelectedItem() ) ) {
            ConfigManager.setTheme( themeSelection.getSelectedItem() );
            MCLauncherGuiController.forceThemeRefresh();
            // The menu RGB effect derives its accent from the active
            // theme — repaint so the user's keyboard reflects the new
            // theme immediately instead of waiting for the next idle
            // tick / game-exit transition.
            com.micatechnologies.minecraft.launcher.rgb.RgbIntegration.onMenu();
        }

        // Store language override. The first dropdown item is the
        // "Use OS Language" sentinel which clears the override; any
        // other selection maps back to a BCP-47 tag via the
        // SupportedLocales lookup. New value takes effect on the
        // next launcher restart — Locale.setDefault has already run
        // for this session and the 89 static-final translation
        // fields are locked at the launch-time bundle.
        if ( languageSelection != null && languageSelection.getSelectedItem() != null ) {
            ConfigManager.setLocaleOverride( selectedLanguageOverrideTag() );
        }

        // Store proxy settings. An enabled proxy with no host used to be saved as "on" while
        // every request went direct; save it as off instead and say so.
        boolean proxyEnabled = proxyEnableCheckBox.isSelected();
        if ( proxyHostMissing( proxyEnabled, proxyHostField.getText() ) ) {
            proxyEnabled = false;
            GUIUtilities.JFXPlatformRun( () -> proxyEnableCheckBox.setSelected( false ) );
            GUIUtilities.showWarningMessage( LocalizationManager.get( "settings.proxy.hostRequired" ), stage );
        }
        ConfigManager.setProxyEnable( proxyEnabled );
        ConfigManager.setProxyHost( proxyHostField.getText() );
        ConfigManager.setProxyPort( proxyPortSpinner.getValue() );
        String selectedProxyType = proxyTypeSelection.getSelectedItem();
        if ( selectedProxyType != null ) {
            ConfigManager.setProxyType( selectedProxyType );
        }
        NetworkUtilities.reloadProxy();

        // Store JVM preset selection: only a preset the user actually picked replaces the
        // saved args; "Custom" keeps generated or hand-edited args as they are.
        String argsToSave = jvmArgsToPersist( jvmPresetIndexOf( jvmPresetSelection.getSelectedItem() ),
                                              ConfigManager.getCustomJvmArgs() );
        if ( argsToSave != null ) {
            ConfigManager.setCustomJvmArgs( argsToSave );
        }
    }

    /** Largest heap, in MB, at which the JVM still uses compressed object pointers (with margin:
     *  the real limit is just under 32 GB). */
    static final long COMPRESSED_OOPS_MAX_HEAP_MB = 31L * 1024L;

    /**
     * Whether a max-RAM change newly goes past the compressed-oops limit. Pure, for testing.
     *
     * @param previousMb the max RAM saved before, in MB
     * @param newMb      the max RAM being saved, in MB
     *
     * @return {@code true} when {@code newMb} is above the limit and {@code previousMb} was not
     *
     * @since 2026.10
     */
    static boolean crossesCompressedOopsLimit( long previousMb, long newMb ) {
        return newMb > COMPRESSED_OOPS_MAX_HEAP_MB && previousMb <= COMPRESSED_OOPS_MAX_HEAP_MB;
    }

    /**
     * Whether the proxy is switched on without a host to connect to. Pure, for testing.
     *
     * @param enabled whether the proxy is switched on
     * @param host    the proxy host field (may be null)
     *
     * @return {@code true} when the proxy is on but the host is blank
     *
     * @since 2026.10
     */
    static boolean proxyHostMissing( boolean enabled, String host ) {
        return enabled && ( host == null || host.isBlank() );
    }

    /**
     * Selects the preset whose args equal {@code args}, or the "Custom" entry when none does.
     * Must run on the FX thread.
     *
     * @param args the saved JVM args
     */
    private void selectJvmPresetFor( String args ) {
        int index = jvmPresetIndexForArgs( args );
        jvmPresetSelection.selectItem( index >= 0
                                       ? ConfigConstants.JVM_PRESET_NAMES[ index ]
                                       : LocalizationManager.get( "settings.jvmPreset.custom" ) );
    }

    /**
     * Finds the preset whose args string equals {@code args}. Pure, for testing.
     *
     * @param args JVM args (may be null)
     *
     * @return the index into {@link ConfigConstants#JVM_PRESET_ARGS}, or {@code -1} when the args
     *         match no preset (they are custom)
     *
     * @since 2026.10
     */
    static int jvmPresetIndexForArgs( String args ) {
        for ( int i = 0; i < ConfigConstants.JVM_PRESET_ARGS.length; i++ ) {
            if ( ConfigConstants.JVM_PRESET_ARGS[ i ].equals( args ) ) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Maps a preset-picker label to its index in {@link ConfigConstants#JVM_PRESET_NAMES}. Pure,
     * for testing.
     *
     * @param selectedName the picker's selected label (may be null)
     *
     * @return the preset's index, or {@code -1} for "Custom", nothing selected, or an unknown label
     *
     * @since 2026.10
     */
    static int jvmPresetIndexOf( String selectedName ) {
        for ( int i = 0; i < ConfigConstants.JVM_PRESET_NAMES.length; i++ ) {
            if ( ConfigConstants.JVM_PRESET_NAMES[ i ].equals( selectedName ) ) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Decides what a save writes to the custom JVM args. Pure, for testing; Save and the
     * unsaved-changes check both use it, so they cannot disagree.
     *
     * @param selectedPresetIndex the picked preset (see {@link #jvmPresetIndexOf}), or {@code -1}
     *                            for "Custom"
     * @param savedArgs           the JVM args currently saved
     *
     * @return the args to write, or {@code null} when nothing changes: "Custom" is selected, or the
     *         selected preset's args are already the saved ones
     *
     * @since 2026.10
     */
    static String jvmArgsToPersist( int selectedPresetIndex, String savedArgs ) {
        if ( selectedPresetIndex < 0 || selectedPresetIndex >= ConfigConstants.JVM_PRESET_ARGS.length ) {
            return null;
        }
        String presetArgs = ConfigConstants.JVM_PRESET_ARGS[ selectedPresetIndex ];
        return presetArgs.equals( savedArgs ) ? null : presetArgs;
    }

    /**
     * Resolves the BCP-47 override tag a language-dropdown index maps to: index 0
     * is the "Use OS Language" sentinel and any index outside the list (including
     * -1, no selection) clears the override; index {@code i > 0} is
     * {@code SupportedLocales.ENTRIES[i - 1]}. Mapping by index keeps the lookup
     * independent of the localized sentinel label. Pure + static so it can be
     * unit-tested without an FX scene.
     *
     * @param selectedIndex the dropdown's selected index
     *
     * @return the override tag for that index, or {@code ""} for OS-default
     */
    static String overrideTagForIndex( int selectedIndex ) {
        var entries = com.micatechnologies.minecraft.launcher.consts.localization.SupportedLocales.ENTRIES;
        if ( selectedIndex < 1 || selectedIndex > entries.size() ) {
            return "";
        }
        return entries.get( selectedIndex - 1 ).tag();
    }

    /**
     * Whether the dropdown selection represents a language change relative to the
     * saved override — i.e. the Save &amp; Restart shortcut should be shown. Pure +
     * static for unit testing; the live UI passes the current selection index and
     * {@code ConfigManager.getLocaleOverride()}.
     *
     * @param selectedIndex    the dropdown's selected index
     * @param savedOverrideTag the persisted locale override (may be null/blank for OS-default)
     *
     * @return true when the selection differs from what is saved
     */
    static boolean isLanguageChangePending( int selectedIndex, String savedOverrideTag ) {
        String saved = savedOverrideTag == null ? "" : savedOverrideTag;
        return !overrideTagForIndex( selectedIndex ).equalsIgnoreCase( saved );
    }

    /**
     * Resolves the BCP-47 override tag the language dropdown's current selection
     * maps to (or {@code ""} for OS-default). Instance wrapper over
     * {@link #overrideTagForIndex(int)} used by {@link #persistSettings()}.
     *
     * @return the override tag for the current selection, or {@code ""} for OS-default
     */
    private String selectedLanguageOverrideTag() {
        if ( languageSelection == null ) {
            return "";
        }
        return overrideTagForIndex( languageSelection.getSelectedIndex() );
    }

    /**
     * Shows the Save &amp; Restart button only when the language dropdown's
     * resolved override tag differs from the saved override — i.e. a language
     * change is pending that a relaunch would apply. Toggles both visibility and
     * managed-ness so the button takes no layout space while hidden. Must run on
     * the FX thread.
     */
    private void refreshSaveAndRestartButton() {
        if ( saveAndRestartBtn == null ) {
            return;
        }
        int selectedIndex = languageSelection == null ? -1 : languageSelection.getSelectedIndex();
        boolean pending = isLanguageChangePending( selectedIndex, ConfigManager.getLocaleOverride() );
        saveAndRestartBtn.setVisible( pending );
        saveAndRestartBtn.setManaged( pending );
    }

    /**
     * Checks whether any settings in the UI differ from the persisted config values.
     *
     * @return true if any setting has been changed by the user
     *
     * @since 3.0
     */
    private boolean hasUnsavedChanges() {
        long currentMinRamMb = ( long ) ( minRamGb.getValue() * 1024 );
        long currentMaxRamMb = ( long ) ( maxRamGb.getValue() * 1024 );
        if ( currentMinRamMb != ConfigManager.getMinRam() ) return true;
        if ( currentMaxRamMb != ConfigManager.getMaxRam() ) return true;
        if ( debugCheckBox.isSelected() != ConfigManager.getDebugLogging() ) return true;
        if ( discordCheckBox.isSelected() != ConfigManager.getDiscordRpcEnable() ) return true;
        if ( discordInvitesCheckBox.isSelected() != ConfigManager.getDiscordInvitesEnable() ) return true;
        if ( windowResizeCheckBox.isSelected() != ConfigManager.getResizableWindows() ) return true;
        if ( enhancedLoggingCheckBox.isSelected() != ConfigManager.getEnhancedLogging() ) return true;
        if ( inGameConsoleCheckBox.isSelected() != ConfigManager.getInGameConsoleEnable() ) return true;
        if ( batteryThrottleCheckBox.isSelected() != ConfigManager.getBatteryThrottleEnable() ) return true;
        if ( lwjglArmPatchCheckBox.isSelected() != ConfigManager.getLwjglArmPatchEnable() ) return true;
        String selectedTheme = themeSelection.getSelectedItem();
        if ( selectedTheme != null && !selectedTheme.equalsIgnoreCase( ConfigManager.getTheme() ) ) return true;

        // Proxy settings (persistSettings writes these — must be dirty-checked too).
        if ( proxyEnableCheckBox.isSelected() != ConfigManager.getProxyEnable() ) return true;
        if ( !proxyHostField.getText().equals( ConfigManager.getProxyHost() ) ) return true;
        if ( proxyPortSpinner.getValue() != null
                && proxyPortSpinner.getValue() != ConfigManager.getProxyPort() ) return true;
        String selectedProxyType = proxyTypeSelection.getSelectedItem();
        if ( selectedProxyType != null && !selectedProxyType.equals( ConfigManager.getProxyType() ) ) return true;

        // Console log line cap.
        if ( consoleLogMaxLinesSelection != null && consoleLogMaxLinesSelection.getSelectedItem() != null ) {
            int idx = consoleLogMaxLinesSelection.getSelectedIndex();
            if ( idx >= 0 && idx < ConfigConstants.CONSOLE_LOG_MAX_LINES_PRESETS.length
                    && ConfigConstants.CONSOLE_LOG_MAX_LINES_PRESETS[ idx ] != ConfigManager.getConsoleLogMaxLines() ) {
                return true;
            }
        }

        // JVM preset — dirty only when a save would write different args ("Custom" never does).
        if ( jvmArgsToPersist( jvmPresetIndexOf( jvmPresetSelection.getSelectedItem() ),
                               ConfigManager.getCustomJvmArgs() ) != null ) {
            return true;
        }

        // Language override (BCP-47 tag, or empty for OS detection).
        if ( languageSelection != null && languageSelection.getSelectedItem() != null
                && !selectedLanguageOverrideTag().equalsIgnoreCase( ConfigManager.getLocaleOverride() ) ) {
            return true;
        }

        return false;
    }

    /**
     * Shows what a settings import would change and asks the user to apply it. Blocks until
     * answered; call off the JavaFX thread.
     *
     * @param plan the import plan
     *
     * @return {@code true} when the user chose to apply it; {@code false} when declined, or
     *         when the file changes nothing (the user is told so)
     *
     * @since 2026.12
     */
    private boolean confirmSettingsImport( com.micatechnologies.minecraft.launcher.config.SettingsTransfer.Plan plan )
    {
        String title = LocalizationManager.get( "settings.fileChooser.importTitle" );
        StringBuilder body = new StringBuilder();
        for ( var change : plan.changes() ) {
            // Values are capped short so every change fits in the dialog: none may be hidden.
            body.append( LocalizationManager.format( "dialog.settings.import.change", change.key(),
                    com.micatechnologies.minecraft.launcher.utilities.UntrustedText.singleLine( change.from(), 32 ),
                    com.micatechnologies.minecraft.launcher.utilities.UntrustedText.singleLine( change.to(), 32 ) ) )
                .append( '\n' );
        }
        if ( !plan.skipped().isEmpty() ) {
            body.append( '\n' ).append( LocalizationManager.format( "dialog.settings.import.skipped",
                                                                     plan.skipped().size() ) );
        }
        if ( !plan.changesAnything() ) {
            GUIUtilities.showQuestionMessageMultiline( title,
                                                       LocalizationManager.get( "dialog.settings.import.nothing" ),
                                                       body.toString().strip(),
                                                       LocalizationManager.get( "dialog.button.ok" ),
                                                       LocalizationManager.get( "dialog.button.cancel" ), stage );
            return false;
        }
        return GUIUtilities.showQuestionMessageMultiline( title,
                                                          LocalizationManager.get( "dialog.settings.import.header" ),
                                                          body.toString().strip(),
                                                          LocalizationManager.get( "dialog.settings.import.apply" ),
                                                          LocalizationManager.get( "dialog.button.cancel" ),
                                                          stage ) == 1;
    }

    /**
     * Repaints the MCP status line from live server state: the loopback port when running,
     * and how many clients are connected.
     *
     * <p>Deliberately shows the port but never the bearer token. The token is a credential
     * that grants full MCP access, and a Settings page is a screenshot away from a support
     * thread.</p>
     *
     * @since 3.0
     */
    private void refreshMcpStatusLabel()
    {
        if ( mcpStatusLabel == null ) {
            return;
        }
        boolean running = com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.isRunning();
        String status = running
                        ? LocalizationManager.format( "settings.mcp.status.running",
                                                      com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.getPort() )
                                + "  \u2022  "
                                + LocalizationManager.format( "settings.mcp.status.sessions",
                                                              com.micatechnologies.minecraft.launcher.mcp.McpBootstrap
                                                                      .getSessions().size() )
                        : com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.getPortConflict() > 0
                          ? LocalizationManager.format( "settings.mcp.status.portInUse",
                                                        String.valueOf( com.micatechnologies.minecraft.launcher.mcp
                                                                                .McpBootstrap.getPortConflict() ) )
                          : LocalizationManager.get( "settings.mcp.status.stopped" );
        mcpStatusLabel.setText( status );

        if ( mcpGrantsLabel != null ) {
            int grants = com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.getGrants()
                    .liveGrants( System.currentTimeMillis() ).size();
            mcpGrantsLabel.setText( LocalizationManager.format( "settings.mcp.grants.count", grants ) );
        }
        refreshMcpSessionRows();
        refreshMcpActivityRows();
    }

    /**
     * Rebuilds the recent-activity list.
     *
     * <p>Consent answers "may this happen?"; this answers "what happened?". A user who
     * approved something hours ago has no other way to see what they agreed to.</p>
     *
     * <p>The entries are already redacted — {@code McpActivityLog} strips credentials on the
     * way in rather than on the way out, so nothing sensitive is held in memory to begin with.
     * That matters here specifically: a Settings page is one screenshot away from a support
     * thread.</p>
     *
     * @since 3.0
     */
    private void refreshMcpActivityRows()
    {
        if ( mcpActivityList == null ) {
            return;
        }
        mcpActivityList.getChildren().clear();

        var entries = com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.getActivity().recent();
        if ( entries.isEmpty() ) {
            mcpActivityList.getChildren().add(
                    new Label( LocalizationManager.get( "settings.mcp.activity.none" ) ) );
            return;
        }
        long now = System.currentTimeMillis();
        int shown = 0;
        for ( var entry : entries ) {
            if ( shown++ >= MCP_ACTIVITY_ROWS_SHOWN ) {
                break;
            }
            mcpActivityList.getChildren().add( new Label( LocalizationManager.format(
                    "settings.mcp.activity.entry",
                    describeElapsed( now - entry.timestampMs() ),
                    entry.toolName(),
                    LocalizationManager.get( "settings.mcp.activity.decision."
                                                     + entry.decision().name().toLowerCase( java.util.Locale.ROOT ) ) ) ) );
        }
    }

    /**
     * Rebuilds the connected-client list from live server state.
     *
     * <p>Shows the client's self-reported name, how long it has been connected, and how many
     * tool calls it has made. The name is untrusted text supplied by the client — any client
     * can claim any name — so it is display context only, never an authorization input, and a
     * blank one renders as a neutral placeholder rather than an empty row.</p>
     *
     * <p>Nothing pushes session changes into this screen, so the list is a snapshot taken when
     * the pane is built or the Refresh button is pressed. A live-updating list would need an
     * observable registry and a listener to unregister on teardown; a refresh button is the
     * honest version of that for now.</p>
     *
     * @since 3.0
     */
    private void refreshMcpSessionRows()
    {
        if ( mcpSessionList == null ) {
            return;
        }
        mcpSessionList.getChildren().clear();

        var sessions = com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.getSessions();
        if ( sessions.isEmpty() ) {
            mcpSessionList.getChildren().add(
                    new Label( LocalizationManager.get( "settings.mcp.sessions.none" ) ) );
            return;
        }
        long now = System.currentTimeMillis();
        for ( var session : sessions ) {
            String name = session.getClientName() == null || session.getClientName().isBlank()
                          ? LocalizationManager.get( "settings.mcp.sessions.unnamed" )
                          : session.getClientName();
            mcpSessionList.getChildren().add( new Label( LocalizationManager.format(
                    "settings.mcp.sessions.entry", name,
                    describeElapsed( now - session.getConnectedAtMs() ),
                    session.getCallCount() ) ) );
        }
    }

    /**
     * Renders an elapsed duration coarsely, in whichever unit reads best.
     *
     * @param elapsedMs how long ago, in milliseconds
     *
     * @return the localized description
     */
    private static String describeElapsed( long elapsedMs )
    {
        long minutes = elapsedMs / 60_000L;
        if ( minutes < 1 ) {
            return LocalizationManager.get( "settings.mcp.sessions.justNow" );
        }
        if ( minutes < 60 ) {
            return LocalizationManager.format( "settings.mcp.sessions.minutesAgo", minutes );
        }
        return LocalizationManager.format( "settings.mcp.sessions.hoursAgo", minutes / 60 );
    }


    /**
     * Builds one permission row per MCP tool: its title, its risk class, and a policy combo.
     *
     * <p>The rows come from {@code McpBootstrap.describeTools()} rather than from the running
     * server, so permissions can be reviewed and set while the feature is switched off. A
     * permissions screen that stays empty until you enable the thing you are trying to
     * configure would be the wrong way round.</p>
     *
     * <p>Each row shows the tool's risk class beside its name. That is the context that makes
     * "always allow" a real decision rather than a shrug — the difference between granting it
     * to a listing tool and to one that deletes a modpack.</p>
     *
     * @since 3.0
     */
    private void buildMcpToolPolicyRows()
    {
        if ( mcpToolPolicyList == null ) {
            return;
        }
        mcpToolPolicyList.getChildren().clear();

        var policies = com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.getPolicies();
        java.util.List< String > labels = java.util.List.of(
                LocalizationManager.get( "settings.mcp.policy.default" ),
                LocalizationManager.get( "settings.mcp.policy.alwaysAllow" ),
                LocalizationManager.get( "settings.mcp.policy.ask" ),
                LocalizationManager.get( "settings.mcp.policy.disabled" ) );

        for ( var tool : com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.describeTools() ) {
            javafx.scene.layout.HBox row = new javafx.scene.layout.HBox( 8 );
            row.setAlignment( javafx.geometry.Pos.CENTER_LEFT );

            Label name = new Label( LocalizationManager.format( "settings.mcp.tool.label", tool.title(),
                                                                tool.riskClass().displayName() ) );
            name.setMinWidth( 240 );

            MFXComboBox< String > combo = new MFXComboBox<>();
            combo.setItems( javafx.collections.FXCollections.observableArrayList( labels ) );
            combo.selectItem( labels.get( indexOfPolicy( policies.policyFor( tool.name() ) ) ) );
            combo.getSelectionModel().selectedIndexProperty().addListener( ( obs, oldV, newV ) -> {
                int index = newV == null ? 0 : newV.intValue();
                policies.setPolicy( tool.name(), policyForIndex( index ) );
            } );

            row.getChildren().addAll( name, combo );
            mcpToolPolicyList.getChildren().add( row );
        }
    }

    /**
     * Maps a stored policy to its combo index. An unset policy is index 0, "Default".
     *
     * @param policy the stored policy, or {@code null}
     *
     * @return the combo index
     */
    private static int indexOfPolicy(
            com.micatechnologies.minecraft.launcher.mcp.approval.McpApprovalPolicy policy )
    {
        if ( policy == null ) {
            return 0;
        }
        return switch ( policy ) {
            case ALWAYS_ALLOW -> 1;
            case ASK -> 2;
            case DISABLED -> 3;
        };
    }

    /**
     * Maps a combo index back to a policy. Index 0 clears the policy back to the risk-class
     * default rather than storing one.
     *
     * @param index the combo index
     *
     * @return the policy, or {@code null} to clear
     */
    private static com.micatechnologies.minecraft.launcher.mcp.approval.McpApprovalPolicy
    policyForIndex( int index )
    {
        return switch ( index ) {
            case 1 -> com.micatechnologies.minecraft.launcher.mcp.approval.McpApprovalPolicy.ALWAYS_ALLOW;
            case 2 -> com.micatechnologies.minecraft.launcher.mcp.approval.McpApprovalPolicy.ASK;
            case 3 -> com.micatechnologies.minecraft.launcher.mcp.approval.McpApprovalPolicy.DISABLED;
            default -> null;
        };
    }


    /**
     * Wires the "connecting a client" snippet box.
     *
     * <p>The snippet is generated rather than written into the help text because the part that
     * matters is install-specific: where this launcher actually lives, and whether it is a
     * native executable or a JAR needing {@code java -jar}. A generic example would be wrong on
     * macOS, where the path contains spaces.</p>
     *
     * <p>Every stdio form is preferred over raw HTTP because the relay reads the endpoint file
     * itself — so the bearer token never lands in a client's config file, where it would sit in
     * plaintext and go stale on the next launch.</p>
     *
     * @since 3.0
     */
    private void buildMcpClientSetup()
    {
        if ( mcpClientSelection == null || mcpSetupSnippet == null ) {
            return;
        }
        java.util.List< String > labels = java.util.List.of(
                LocalizationManager.get( "settings.mcp.connect.client.claudeCode" ),
                LocalizationManager.get( "settings.mcp.connect.client.cursor" ),
                LocalizationManager.get( "settings.mcp.connect.client.codex" ),
                LocalizationManager.get( "settings.mcp.connect.client.http" ),
                LocalizationManager.get( "settings.mcp.connect.client.stdio" ) );
        mcpClientSelection.setItems( javafx.collections.FXCollections.observableArrayList( labels ) );
        mcpClientSelection.getSelectionModel().selectedIndexProperty().addListener(
                ( obs, oldV, newV ) -> renderMcpSetupSnippet( newV == null ? 0 : newV.intValue() ) );
        mcpClientSelection.selectItem( labels.get( 0 ) );
        renderMcpSetupSnippet( 0 );

        if ( mcpRevealTokenBtn != null ) {
            mcpRevealTokenBtn.setOnAction( e -> {
                mcpTokenRevealed = !mcpTokenRevealed;
                refreshMcpConnectionDetails();
            } );
        }
        if ( mcpCopyTokenBtn != null ) {
            mcpCopyTokenBtn.setOnAction( e -> copyToClipboard(
                    com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.ensureToken() ) );
        }
        if ( mcpRegenTokenBtn != null ) {
            // Regenerating invalidates every client already configured, so it asks first.
            mcpRegenTokenBtn.setOnAction( e -> {
                int answer = GUIUtilities.showQuestionMessage(
                        LocalizationManager.get( "dialog.mcp.regenToken.title" ),
                        LocalizationManager.get( "dialog.mcp.regenToken.header" ),
                        LocalizationManager.get( "dialog.mcp.regenToken.body" ),
                        LocalizationManager.get( "dialog.mcp.regenToken.button.regenerate" ),
                        LocalizationManager.get( "dialog.button.cancel" ),
                        MCLauncherGuiController.getTopStageOrNull() );
                if ( answer == 1 ) {
                    com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.regenerateToken();
                    refreshMcpConnectionDetails();
                    renderMcpSetupSnippet( mcpClientSelection == null ? 0
                                           : mcpClientSelection.getSelectionModel().getSelectedIndex() );
                    refreshMcpStatusLabel();
                }
            } );
        }
        refreshMcpConnectionDetails();

        if ( mcpCopySetupBtn != null ) {
            mcpCopySetupBtn.setOnAction( e -> {
                javafx.scene.input.ClipboardContent content = new javafx.scene.input.ClipboardContent();
                content.putString( mcpSetupSnippet.getText() );
                javafx.scene.input.Clipboard.getSystemClipboard().setContent( content );
                mcpCopySetupBtn.setText( LocalizationManager.get( "settings.mcp.connect.copied" ) );
            } );
        }
    }

    /**
     * Renders the snippet for one client into the text area.
     *
     * @param clientIndex the index of the selected client in the combo
     */
    private void renderMcpSetupSnippet( int clientIndex )
    {
        if ( mcpSetupSnippet == null ) {
            return;
        }
        com.micatechnologies.minecraft.launcher.mcp.McpClientSetup.Client[] clients =
                com.micatechnologies.minecraft.launcher.mcp.McpClientSetup.Client.values();
        int index = clientIndex < 0 || clientIndex >= clients.length ? 0 : clientIndex;
        try {
            String launcherPath = com.micatechnologies.minecraft.launcher.system.DesktopShortcutManager
                    .resolveLauncherPath();
            boolean nativeExe = !com.micatechnologies.minecraft.launcher.mcp.McpClientSetup
                    .isJar( launcherPath );
            mcpSetupSnippet.setText(
                    com.micatechnologies.minecraft.launcher.mcp.McpClientSetup.snippet(
                            clients[ index ], launcherPath, nativeExe, effectiveMcpPort(),
                            com.micatechnologies.minecraft.launcher.mcp.McpEndpointFile.defaultPath()
                                    .toString(),
                            com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.ensureToken() ) );
        }
        catch ( Exception e ) {
            // A snippet that cannot be built is not worth failing the whole settings pane over.
            Logger.logWarningSilent( LocalizationManager.get( "log.settings.mcpSnippetFailed" ) );
            mcpSetupSnippet.setText( "" );
        }
        if ( mcpCopySetupBtn != null ) {
            mcpCopySetupBtn.setText( LocalizationManager.get( "settings.mcp.connect.copy" ) );
        }
    }


    /**
     * Repaints the endpoint URL and the token line.
     *
     * <p>The token is shown here at all, masked by default, because a user configuring an HTTP
     * client has to be able to copy it. That is a deliberate reversal of the earlier position
     * that a Settings pane must never display it — which was right while the token rotated
     * every launch and only the stdio relay ever read it.</p>
     *
     * @since 3.0
     */
    private void refreshMcpConnectionDetails()
    {
        if ( mcpEndpointLabel != null ) {
            mcpEndpointLabel.setText(
                    com.micatechnologies.minecraft.launcher.mcp.McpClientSetup.endpointUrl(
                            effectiveMcpPort() ) );
        }
        if ( mcpTokenLabel != null ) {
            String token = com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.ensureToken();
            mcpTokenLabel.setText( mcpTokenRevealed ? token
                                   : com.micatechnologies.minecraft.launcher.mcp.McpAccessToken
                                           .mask( token ) );
        }
        if ( mcpRevealTokenBtn != null ) {
            mcpRevealTokenBtn.setText( LocalizationManager.get(
                    mcpTokenRevealed ? "settings.mcp.connect.token.hide"
                                     : "settings.mcp.connect.token.reveal" ) );
        }
    }

    /**
     * The port a client should actually use: the one the server bound if it is running, and
     * otherwise the configured one.
     *
     * <p>They differ only when the port setting was changed while the server was running,
     * until it restarts on the new one.</p>
     *
     * @return the port to display
     */
    private static int effectiveMcpPort()
    {
        int bound = com.micatechnologies.minecraft.launcher.mcp.McpBootstrap.getPort();
        return bound > 0 ? bound : ConfigManager.getMcpPort();
    }

    /**
     * Puts text on the system clipboard.
     *
     * @param text the text to copy
     */
    private static void copyToClipboard( String text )
    {
        javafx.scene.input.ClipboardContent content = new javafx.scene.input.ClipboardContent();
        content.putString( text == null ? "" : text );
        javafx.scene.input.Clipboard.getSystemClipboard().setContent( content );
    }


    /**
     * Fills the interface-scale row: a connected button group of the offered scales, labelled in
     * the locale's percent format, the current one selected.
     */
    private void buildUiScaleGroup()
    {
        uiScaleGroup.getChildren().clear();
        java.text.NumberFormat percentFormat = java.text.NumberFormat.getPercentInstance();
        int count = UiScale.PERCENTS.length;
        for ( int i = 0; i < count; i++ ) {
            int percent = UiScale.PERCENTS[ i ];
            MFXButton b = new MFXButton( percentFormat.format( percent / 100.0 ) );
            b.setMinWidth( javafx.scene.layout.Region.USE_PREF_SIZE );
            b.getStyleClass().add( SettingsNavTile.positionClass( i, count ) );
            b.setOnAction( e -> {
                UiScale.setPercent( percent );
                ConfigManager.setUiScalePercent( percent );
                markUiScaleSelection();
            } );
            b.setUserData( percent );
            uiScaleGroup.getChildren().add( b );
        }
        markUiScaleSelection();
    }

    /** Marks the button for the current scale as selected. */
    private void markUiScaleSelection()
    {
        int current = UiScale.percent();
        for ( javafx.scene.Node n : uiScaleGroup.getChildren() ) {
            n.getStyleClass().remove( "selected" );
            if ( Integer.valueOf( current ).equals( n.getUserData() ) ) {
                n.getStyleClass().add( "selected" );
            }
        }
    }
}
