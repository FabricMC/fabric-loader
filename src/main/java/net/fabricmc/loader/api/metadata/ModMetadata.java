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

package net.fabricmc.loader.api.metadata;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.jetbrains.annotations.ApiStatus;

import net.fabricmc.loader.api.Version;

/**
 * The metadata of a mod.
 *
 * <p>None of the values returned here are intended to be modified.
 */
public interface ModMetadata {
	/**
	 * Returns the type of the mod.
	 *
	 * <p>The types may be {@code fabric} or {@code builtin} by default.</p>
	 *
	 * @return the type of the mod
	 */
	String getType();

	// When adding getters, follow the order as presented on the wiki.
	// No defaults.

	/**
	 * Returns the mod's ID.
	 *
	 * <p>A mod's id must have only lowercase letters, digits, {@code -}, or {@code _}.</p>
	 *
	 * @return the mod's ID.
	 */
	String getId();

	@Deprecated
	default Collection<String> getProvides() {
		Collection<? extends ProvidedMod> mods = getAdditionallyProvidedMods();
		if (mods.isEmpty()) return Collections.emptyList();

		List<String> ret = new ArrayList<>(mods.size());

		for (ProvidedMod mod : mods) {
			ret.add(mod.getId());
		}

		return ret;
	}

	/**
	 * Return mods additionally provided by this mod as declared by the {@code provides} directive.
	 *
	 * <p>This does not relate to nested (JIJ) mods, provided mods are supposed to be represented by this mod itself.
	 * Typical implementations include offered APIs, emulation or compatibility layers.
	 *
	 * @return additionally provided mods (excluding this mod)
	 */
	@ApiStatus.Experimental // preview feature
	Collection<? extends ProvidedMod> getAdditionallyProvidedMods();

	/**
	 * Returns the mod's version.
	 */
	Version getVersion();

	/**
	 * Returns the mod's environment.
	 */
	ModEnvironment getEnvironment();

	ModLoadCondition getLoadCondition();

	/**
	 * Returns all of the mod's dependencies.
	 */
	Collection<? extends ModDependency> getDependencies();

	/**
	 * Returns the mod's required dependencies, without which the Loader will terminate loading.
	 *
	 * @deprecated Use {@link #getDependencies()} and filter for {@link ModDependency.Kind#DEPENDS} instead
	 */
	@Deprecated
	default Collection<ModDependency> getDepends() {
		return getDependencies().stream().filter(d -> d.getKind() == ModDependency.Kind.DEPENDS).collect(Collectors.toList());
	}

	/**
	 * Returns the mod's recommended dependencies, without which the Loader will emit a warning.
	 *
	 * @deprecated Use {@link #getDependencies()} and filter for {@link ModDependency.Kind#RECOMMENDS} instead
	 */
	@Deprecated
	default Collection<ModDependency> getRecommends() {
		return getDependencies().stream().filter(d -> d.getKind() == ModDependency.Kind.RECOMMENDS).collect(Collectors.toList());
	}

	/**
	 * Returns the mod's suggested dependencies.
	 *
	 * @deprecated Use {@link #getDependencies()} and filter for {@link ModDependency.Kind#SUGGESTS} instead
	 */
	@Deprecated
	default Collection<ModDependency> getSuggests() {
		return getDependencies().stream().filter(d -> d.getKind() == ModDependency.Kind.SUGGESTS).collect(Collectors.toList());
	}

	/**
	 * Returns the mod's conflicts, with which the Loader will emit a warning.
	 *
	 * @deprecated Use {@link #getDependencies()} and filter for {@link ModDependency.Kind#CONFLICTS} instead
	 */
	@Deprecated
	default Collection<ModDependency> getConflicts() {
		return getDependencies().stream().filter(d -> d.getKind() == ModDependency.Kind.CONFLICTS).collect(Collectors.toList());
	}

	/**
	 * Returns the mod's conflicts, with which the Loader will terminate loading.
	 *
	 * @deprecated Use {@link #getDependencies()} and filter for {@link ModDependency.Kind#BREAKS} instead
	 */
	@Deprecated
	default Collection<ModDependency> getBreaks() {
		return getDependencies().stream().filter(d -> d.getKind() == ModDependency.Kind.BREAKS).collect(Collectors.toList());
	}

	/**
	 * Returns the mod's display name.
	 */
	String getName();

	/**
	 * Returns the mod's description.
	 */
	String getDescription();

	/**
	 * Returns the mod's authors.
	 */
	Collection<Person> getAuthors();

	/**
	 * Returns the mod's contributors.
	 */
	Collection<Person> getContributors();

	/**
	 * Returns the mod's contact information.
	 */
	ContactInformation getContact();

	/**
	 * Returns the mod's licenses.
	 */
	Collection<String> getLicense();

	/**
	 * Gets the path to an icon.
	 *
	 * <p>The standard defines icons as square .PNG files, however their
	 * dimensions are not defined - in particular, they are not
	 * guaranteed to be a power of two.</p>
	 *
	 * <p>The preferred size is used in the following manner:
	 * <ul><li>the smallest image larger than or equal to the size
	 * is returned, if one is present;</li>
	 * <li>failing that, the largest image is returned.</li></ul></p>
	 *
	 * @param size the preferred size
	 * @return the icon path, if any
	 */
	Optional<String> getIconPath(int size);

	/**
	 * Get all icons defined for the mod, key=size (may be null) value=path.
	 */
	Map</*@Nullable*/ Integer, String> getIcons();

	/**
	 * Returns if the mod's {@code fabric.mod.json} declares a custom value under {@code key}.
	 *
	 * @param key the key
	 * @return whether a custom value is present
	 */
	boolean containsCustomValue(String key);

	/**
	 * Returns the mod's {@code fabric.mod.json} declared custom value under {@code key}.
	 *
	 * @param key the key
	 * @return the custom value, or {@code null} if no such value is present
	 */
	/* @Nullable */
	CustomValue getCustomValue(String key);

	/**
	 * Gets all custom values defined by this mod.
	 *
	 * <p>Note this map is unmodifiable.
	 *
	 * @return a map containing the custom values this mod defines.
	 */
	Map<String, CustomValue> getCustomValues();

	/**
	 * @deprecated Use {@link #containsCustomValue} instead, this will be removed (can't expose GSON types)!
	 */
	@Deprecated
	default boolean containsCustomElement(String key) {
		return containsCustomValue(key);
	}
}
