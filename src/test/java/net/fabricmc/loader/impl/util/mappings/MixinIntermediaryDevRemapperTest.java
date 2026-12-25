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

package net.fabricmc.loader.impl.util.mappings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.IOException;
import java.io.StringReader;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.fabricmc.mappingio.MappingReader;
import net.fabricmc.mappingio.tree.MemoryMappingTree;

public class MixinIntermediaryDevRemapperTest {
	private static final String MAPPINGS = "tiny\t2\t0\tintermediary\tnamed\n"
			+ "c\tnet/minecraft/class_1\tnet/minecraft/Renderer\n"
			+ "\tf\tLnet/minecraft/class_2;\tfield_1\tlight\n"
			+ "\tm\t(Lnet/minecraft/class_2;)V\tmethod_1\trender\n"
			+ "c\tnet/minecraft/class_2\tnet/minecraft/Light\n";

	private MixinIntermediaryDevRemapper remapper;

	@BeforeEach
	public void setup() throws IOException {
		MemoryMappingTree mappings = new MemoryMappingTree();
		MappingReader.read(new StringReader(MAPPINGS), mappings);
		remapper = new MixinIntermediaryDevRemapper(mappings, "intermediary", "named");
	}

	@Test
	public void mapsIntermediaryMethod() {
		assertEquals("render", remapper.mapMethodName("net/minecraft/class_1", "method_1", "(Lnet/minecraft/class_2;)V"));
		assertEquals("render", remapper.mapMethodName("net/minecraft/class_1", "method_1", null));
	}

	// the mixins of a statically remapped mod are already named when they get here
	@Test
	public void keepsNamedMethod() {
		assertEquals("render", remapper.mapMethodName("net/minecraft/Renderer", "render", "(Lnet/minecraft/Light;)V"));
		assertEquals("render", remapper.mapMethodName("net/minecraft/Renderer", "render", null));
	}

	@Test
	public void keepsNamedField() {
		assertEquals("light", remapper.mapFieldName("net/minecraft/Renderer", "light", "Lnet/minecraft/Light;"));
		assertEquals("light", remapper.mapFieldName("net/minecraft/Renderer", "light", null));
	}

	@Test
	public void keepsMissingDescriptor() {
		assertNull(remapper.mapDesc(null));
		assertNull(remapper.unmapDesc(null));
	}
}
