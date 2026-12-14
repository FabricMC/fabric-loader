/*
 * Copyright 2016 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.fabricmc.loader.impl.game.patch;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;

import net.fabricmc.loader.impl.launch.FabricLauncher;

public class GameTransformerTest {
	@TempDir
	Path tempDir;

	@Test
	public void reusesPatchedClassNodeForBinaryNameLookup() throws IOException {
		Path gameJar = createJarWithEmptyClass("net/minecraft/server/MinecraftServer");
		AtomicReference<ClassNode> firstEmitted = new AtomicReference<>();
		AtomicReference<ClassNode> secondLoaded = new AtomicReference<>();

		GameTransformer transformer = new GameTransformer(
				addFieldPatch("net.minecraft.server.MinecraftServer", "firstPatchField", firstEmitted, null),
				addFieldPatch("net.minecraft.server.MinecraftServer", "secondPatchField", null, secondLoaded)
		);

		transformer.locateEntrypoints(null, Collections.singletonList(gameJar));

		assertNotNull(firstEmitted.get());
		assertSame(firstEmitted.get(), secondLoaded.get());

		Set<String> fieldNames = readFieldNames(transformer.transform("net.minecraft.server.MinecraftServer"));
		assertTrue(fieldNames.contains("firstPatchField"));
		assertTrue(fieldNames.contains("secondPatchField"));
	}

	@Test
	public void reusesPatchedClassNodeForInternalNameLookup() throws IOException {
		Path gameJar = createJarWithEmptyClass("net/minecraft/server/MinecraftServer");
		AtomicReference<ClassNode> firstEmitted = new AtomicReference<>();
		AtomicReference<ClassNode> secondLoaded = new AtomicReference<>();

		GameTransformer transformer = new GameTransformer(
				addFieldPatch("net.minecraft.server.MinecraftServer", "firstPatchField", firstEmitted, null),
				addFieldPatch("net/minecraft/server/MinecraftServer", "secondPatchField", null, secondLoaded)
		);

		transformer.locateEntrypoints(null, Collections.singletonList(gameJar));

		assertNotNull(firstEmitted.get());
		assertSame(firstEmitted.get(), secondLoaded.get());

		Set<String> fieldNames = readFieldNames(transformer.transform("net.minecraft.server.MinecraftServer"));
		assertTrue(fieldNames.contains("firstPatchField"));
		assertTrue(fieldNames.contains("secondPatchField"));
	}

	@Test
	public void reusesPatchedClassNodeForDefaultPackageClass() throws IOException {
		Path gameJar = createJarWithEmptyClass("ServerMain");
		AtomicReference<ClassNode> firstEmitted = new AtomicReference<>();
		AtomicReference<ClassNode> secondLoaded = new AtomicReference<>();

		GameTransformer transformer = new GameTransformer(
				addFieldPatch("ServerMain", "firstPatchField", firstEmitted, null),
				addFieldPatch("ServerMain", "secondPatchField", null, secondLoaded)
		);

		transformer.locateEntrypoints(null, Collections.singletonList(gameJar));

		assertNotNull(firstEmitted.get());
		assertSame(firstEmitted.get(), secondLoaded.get());

		Set<String> fieldNames = readFieldNames(transformer.transform("ServerMain"));
		assertTrue(fieldNames.contains("firstPatchField"));
		assertTrue(fieldNames.contains("secondPatchField"));
	}

	private static GamePatch addFieldPatch(String lookupName, String fieldName, AtomicReference<ClassNode> emittedOut, AtomicReference<ClassNode> loadedOut) {
		return new GamePatch() {
			@Override
			public void process(FabricLauncher launcher, Function<String, ClassNode> classSource, Consumer<ClassNode> classEmitter) {
				ClassNode node = classSource.apply(lookupName);
				assertNotNull(node);

				if (loadedOut != null) {
					loadedOut.set(node);
				}

				node.fields.add(new FieldNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, fieldName, "I", null, null));
				classEmitter.accept(node);

				if (emittedOut != null) {
					emittedOut.set(node);
				}
			}
		};
	}

	private Path createJarWithEmptyClass(String internalName) throws IOException {
		ClassWriter writer = new ClassWriter(0);
		writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
		writer.visitEnd();

		Path jarPath = tempDir.resolve("game.jar");

		try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
			jos.putNextEntry(new JarEntry(internalName + ".class"));
			jos.write(writer.toByteArray());
			jos.closeEntry();
		}

		return jarPath;
	}

	private static Set<String> readFieldNames(byte[] bytecode) {
		assertNotNull(bytecode);

		ClassNode node = new ClassNode();
		new ClassReader(bytecode).accept(node, 0);
		return node.fields.stream().map(f -> f.name).collect(Collectors.toSet());
	}
}
