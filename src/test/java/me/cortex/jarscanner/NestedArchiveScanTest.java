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

package me.cortex.jarscanner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The signature pass opens archives nested in a jar, and the folder walk picks up litemods and
 * zip mods.
 */
public class NestedArchiveScanTest
{
    /** A class whose one method runs the detector's first signature, instruction for instruction. */
    static byte[] signatureClass()
    {
        ClassWriter cw = new ClassWriter( 0 );
        cw.visit( Opcodes.V1_8, Opcodes.ACC_PUBLIC, "test/Sig", null, "java/lang/Object", null );
        MethodVisitor mv = cw.visitMethod( Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()V", null, null );
        mv.visitCode();
        for ( AbstractInsnNode insn : Detector.SIG1 ) {
            insn.accept( mv );
        }
        mv.visitInsn( Opcodes.RETURN );
        mv.visitMaxs( 20, 1 );
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    public static byte[] zip( String name, byte[] content ) throws IOException
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try ( ZipOutputStream zos = new ZipOutputStream( out ) ) {
            zos.putNextEntry( new ZipEntry( name ) );
            zos.write( content );
            zos.closeEntry();
        }
        return out.toByteArray();
    }

    private static boolean scan( Path jar, List< String > unreadable ) throws IOException
    {
        return Detector.scan( new JarFile( jar.toFile() ), jar, s -> s, unreadable::add );
    }

    @Test
    void theSignatureClassIsDetectedAtTopLevel( @TempDir Path dir ) throws IOException
    {
        Path jar = dir.resolve( "plain.jar" );
        Files.write( jar, zip( "test/Sig.class", signatureClass() ) );
        assertTrue( scan( jar, new ArrayList<>() ) );
    }

    @Test
    void aSignatureInAJarInsideAJarIsDetected( @TempDir Path dir ) throws IOException
    {
        byte[] inner = zip( "test/Sig.class", signatureClass() );
        Path jar = dir.resolve( "outer.jar" );
        Files.write( jar, zip( "META-INF/jarjar/inner.jar", inner ) );
        assertTrue( scan( jar, new ArrayList<>() ) );
    }

    @Test
    void anArchiveNestedTooDeeplyMakesTheScanIncomplete( @TempDir Path dir ) throws IOException
    {
        byte[] data = zip( "test/Clean.class", new byte[] { 1, 2, 3 } );
        for ( int i = 0; i < NestedArchives.MAX_DEPTH + 1; i++ ) {
            data = zip( "META-INF/jars/level" + i + ".jar", data );
        }
        Path jar = dir.resolve( "deep.jar" );
        Files.write( jar, data );
        List< String > unreadable = new ArrayList<>();
        assertFalse( scan( jar, unreadable ) );
        assertTrue( unreadable.stream().anyMatch( s -> s.contains( "level" ) ), unreadable.toString() );
    }

    @Test
    void theWalkOpensLitemodsAndZipModsOnly( @TempDir Path root )
    {
        assertTrue( NestedArchives.isScannedFile( root, root.resolve( "mods/a.jar" ) ) );
        assertTrue( NestedArchives.isScannedFile( root, root.resolve( "mods/b.litemod" ) ) );
        assertTrue( NestedArchives.isScannedFile( root, root.resolve( "mods/1.12.2/c.ZIP" ) ) );
        assertTrue( NestedArchives.isScannedFile( root, root.resolve( "libraries/x.jar" ) ) );
        assertFalse( NestedArchives.isScannedFile( root, root.resolve( "resourcepacks/pack.zip" ) ) );
        assertFalse( NestedArchives.isScannedFile( root, root.resolve( "mods.zip" ) ) );
    }

    @Test
    void aNestedJarWithJunkInFrontIsStillScanned( @TempDir Path dir ) throws IOException
    {
        byte[] zipped = zip( "test/Sig.class", signatureClass() );
        byte[] inner = new byte[ zipped.length + 1 ];
        System.arraycopy( zipped, 0, inner, 1, zipped.length );
        Path innerFile = dir.resolve( "inner.jar" );
        Files.write( innerFile, inner );
        try ( JarFile jf = new JarFile( innerFile.toFile() ) ) {
            assertTrue( jf.getEntry( "test/Sig.class" ) != null, "a central-directory reader sees the class" );
        }
        Path jar = dir.resolve( "outer.jar" );
        Files.write( jar, zip( "META-INF/jarjar/inner.jar", inner ) );
        List< String > unreadable = new ArrayList<>();
        assertTrue( scan( jar, unreadable ) || !unreadable.isEmpty(), "missed: neither detected nor incomplete" );
    }
}
