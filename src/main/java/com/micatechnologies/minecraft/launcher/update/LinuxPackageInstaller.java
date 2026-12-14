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

package com.micatechnologies.minecraft.launcher.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

/**
 * Installs a {@code .deb} or {@code .rpm} update through the system package manager, asking for
 * the administrator password with {@code pkexec} (polkit shows the desktop's own prompt).
 *
 * <p>The launcher keeps running while the package is installed: package managers replace files
 * by renaming new ones into place, so the running copy keeps the files it has open, and the new
 * version runs from the restart that follows.
 *
 * <p>The package manager is the friendliest one present: {@code apt-get} and {@code dnf} resolve
 * any new dependency, {@code dpkg} and {@code rpm} are the fallbacks every system of that family
 * has.
 *
 * @since 2026.11
 */
public final class LinuxPackageInstaller
{
    /** pkexec's exit code when the user dismissed the password prompt. */
    static final int PKEXEC_DISMISSED = 126;
    /** pkexec's exit code when the user could not be authorized. */
    static final int PKEXEC_NOT_AUTHORIZED = 127;

    /** The script's exit code when the copy root made does not match the verified hash. */
    static final int CHECKSUM_MISMATCH = 90;

    /**
     * Runs as root. Copies the package from the user's folder into a new folder only root can
     * write, checks the copy against the verified hash, and installs the copy, so the package
     * manager never reads a file the user (or anything running as the user) can still change.
     * Arguments: the package, its SHA-256, the copy's file name, then the package manager command.
     */
    static final String ROOT_SCRIPT = """
            set -eu
            PATH=/usr/sbin:/usr/bin:/sbin:/bin
            src=$1; sum=$2; name=$3; shift 3
            dir=$(mktemp -d /var/tmp/mmcl-update.XXXXXX)
            trap 'rm -rf "$dir"' EXIT
            cp -- "$src" "$dir/$name"
            printf '%s  %s\n' "$sum" "$dir/$name" | sha256sum -c --status - || exit 90
            "$@" "$dir/$name"
            """;

    private LinuxPackageInstaller() { /* static-only */ }

    /**
     * The command that installs a package file as root.
     *
     * @param kind   {@link InstallKind#LINUX_DEB} or {@link InstallKind#LINUX_RPM}
     * @param file   the package file
     * @param sha256 its verified SHA-256, checked again on root's own copy
     * @param exists whether a program path exists
     *
     * @return the command, starting with {@code pkexec}
     *
     * @throws IllegalArgumentException for any other kind
     * @since 2026.11
     */
    static List< String > command( InstallKind kind, Path file, String sha256, Predicate< Path > exists )
    {
        String path = file.toAbsolutePath().toString();
        List< String > manager = switch ( kind ) {
            case LINUX_DEB -> exists.test( Path.of( "/usr/bin/apt-get" ) )
                              ? List.of( "/usr/bin/apt-get", "install", "-y" )
                              : List.of( "/usr/bin/dpkg", "-i" );
            case LINUX_RPM -> exists.test( Path.of( "/usr/bin/dnf" ) )
                              ? List.of( "/usr/bin/dnf", "install", "-y" )
                              : List.of( "/usr/bin/rpm", "-U" );
            default -> throw new IllegalArgumentException( "Not a Linux package install: " + kind );
        };
        // apt and dnf pick the handler by the file's extension.
        String name = kind == InstallKind.LINUX_DEB ? "update.deb" : "update.rpm";
        List< String > command = new java.util.ArrayList<>( List.of( "/usr/bin/pkexec", "/bin/sh", "-c", ROOT_SCRIPT,
                                                                     "sh", path, sha256, name ) );
        command.addAll( manager );
        return command;
    }

    /**
     * Installs the staged package, waiting for the password prompt and the package manager.
     *
     * @param staged the staged update; a {@code .deb} or {@code .rpm}
     * @param runner runs {@code pkexec}
     *
     * @throws UpdateCancelledException when the password prompt was dismissed
     * @throws IOException              when the install failed
     * @since 2026.11
     */
    static void install( StagedUpdate staged, ProcessRunner runner ) throws IOException
    {
        int code = runner.run( command( staged.kind(), staged.file(), staged.sha256(), Files::exists ) );
        if ( code == PKEXEC_DISMISSED || code == PKEXEC_NOT_AUTHORIZED ) {
            throw new UpdateCancelledException( "The administrator password prompt was dismissed" );
        }
        if ( code == CHECKSUM_MISMATCH ) {
            throw new UpdateStager.ChecksumMismatchException( "The package changed after it was checked" );
        }
        if ( code != 0 ) {
            throw new IOException( "The package manager stopped with exit code " + code );
        }
    }
}
