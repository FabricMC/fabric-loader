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

package net.fabricmc.loader.impl.discovery;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.impl.discovery.ModResolver.PhaseSelectHandler;
import net.fabricmc.loader.impl.discovery.ModSolver.AddModVar;
import net.fabricmc.loader.impl.metadata.ModMetadataBuilder.ModDependencyBuilder;
import net.fabricmc.loader.impl.util.Expression.DynamicFunction;
import net.fabricmc.loader.impl.util.Expression.ExpressionEvaluateException;
import net.fabricmc.loader.impl.util.ExpressionFunctions;

public final class ResolutionContext {
	final Collection<ModCandidateImpl> initialMods;
	public final EnvType envType;
	public final Map<String, DynamicFunction> expressionFunctions;
	final Map<String, Set<ModCandidateImpl>> envDisabledMods;
	final PhaseSelectHandler phaseSelectHandler;

	final List<ModCandidateImpl> allModsSorted;
	final Map<String, List<ModCandidateImpl>> modsById = new LinkedHashMap<>(); // linked to ensure consistent execution
	final Map<String, ModCandidateImpl> selectedMods;
	final List<ModCandidateImpl> uniqueSelectedMods;

	final List<ModCandidateImpl> addedMods = new ArrayList<>();
	final List<ModCandidateImpl> currentSelectedMods = new ArrayList<>();

	int nextGateId;

	public ResolutionContext(Collection<ModCandidateImpl> candidates,
			EnvType envType, Map<String, DynamicFunction> expressionFunctions,
			Map<String, Set<ModCandidateImpl>> envDisabledMods,
			PhaseSelectHandler phaseSelectHandler) {
		this.initialMods = candidates;
		this.envType = envType;
		this.expressionFunctions = expressionFunctions;
		this.envDisabledMods = envDisabledMods;
		this.phaseSelectHandler = phaseSelectHandler;

		this.allModsSorted = new ArrayList<>(candidates.size());
		this.selectedMods = new HashMap<>(candidates.size());
		this.uniqueSelectedMods = new ArrayList<>(candidates.size());

		expressionFunctions.put("mod", new DynamicFunction() {
			@Override
			public void checkArgs(Object... args) throws ExpressionEvaluateException {
				ExpressionFunctions.checkString1(args);
			}

			@Override
			public Object evaluate(Object... args) throws ExpressionEvaluateException {
				String modId = (String) args[0];

				List<DomainObject> candidates = new ArrayList<>();
				GatherResult res = gatherMatchingMods(ModDependencyBuilder.create(ModDependency.Kind.DEPENDS, modId).build(), Collections.emptyMap(), false, candidates);
				if (res != GatherResult.UNKNOWN) return res.success;

				return new ModCandidateList(candidates);
			}

			@Override
			public boolean isPartialResult(Object result) {
				return result instanceof ModCandidateList;
			}
		});
	}

	static final class ModCandidateList {
		final List<DomainObject> candidates;

		ModCandidateList(List<DomainObject> candidates) {
			this.candidates = candidates;
		}
	}

	/**
	 * Gather all mods that match a dependency.
	 *
	 * @return 1 if the mod is loadable from preselection (DEPENDS with pre-selection match, BREAKS with pre-selection mismatch),
	 *   2 if the mod is not loadable due to preselection (DEPENDS with pre-selection mismatch, BREAKS with pre-selection match),
	 *   3 if the mod is loadable from not having any candidates (BREAKS without matching candidates),
	 *   4 if the mod is not loadable due to lack of candidates (DEPENDS without matching candidates),
	 *   UNKNOWN if out needs to be evaluated to tell whether the mod is loadable
	 */
	GatherResult gatherMatchingMods(ModDependency dep,
			Map<String, List<AddModVar>> installableMods, boolean removalSim,
			List<DomainObject> out) {
		ModCandidateImpl selectedMod = selectedMods.get(dep.getModId());

		if (selectedMod != null) { // dep mod id is already selected (= present)
			boolean match = ModResolver.depMatches(dep, selectedMod); // version range matches

			if (!removalSim) {
				return match == dep.getKind().isPositive() ? GatherResult.PRESEL_PASS : GatherResult.PRESEL_FAIL; // ..and dep is satisfied/loadable under the constraint (DEPENDS with match or BREAKS without match);
			} else if (match) { // with removalSim pre-selection is considered changeable and thus treated like any other scenario
				out.add(selectedMod);
			}
		}

		List<ModCandidateImpl> available = modsById.get(dep.getModId());

		if (available != null) {
			for (ModCandidateImpl m : available) {
				if (ModResolver.depMatches(dep, m)) out.add(m);
			}
		}

		if (installableMods != null) {
			List<AddModVar> installable = installableMods.get(dep.getModId());

			if (installable != null) {
				for (DomainObject.Mod m : installable) {
					if (dep.matches(m.getVersion())) out.add(m);
				}
			}
		}

		if (out.isEmpty()) { // no match -> BREAKS (negative) is satisfied, DEPENDS (positive) is not
			return dep.getKind().isPositive() ? GatherResult.NO_CANDIDATE_FAIL : GatherResult.NO_CANDIDATE_PASS;
		}

		return GatherResult.UNKNOWN;
	}

	enum GatherResult {
		UNKNOWN(false, false),
		PRESEL_PASS(true, true),
		PRESEL_FAIL(true, false),
		NO_CANDIDATE_PASS(false, true),
		NO_CANDIDATE_FAIL(false, false);

		final boolean presel;
		final boolean success;

		GatherResult(boolean presel, boolean success) {
			this.presel = presel;
			this.success = success;
		}
	}

	public Collection<ModCandidateImpl> getMods(String id) {
		List<ModCandidateImpl> ret = new ArrayList<>();
		ret.addAll(modsById.getOrDefault(id, Collections.emptyList()));
		ModCandidateImpl mod = selectedMods.get(id);
		if (mod != null) ret.add(mod);

		for (ModCandidateImpl m : addedMods) {
			if (m.getId().equals(id)) ret.add(m);
		}

		return ret;
	}

	public Collection<ModCandidateImpl> getMods() {
		List<ModCandidateImpl> ret = new ArrayList<>(allModsSorted.size() + uniqueSelectedMods.size() + addedMods.size());
		ret.addAll(allModsSorted);
		ret.addAll(uniqueSelectedMods);
		ret.addAll(addedMods);

		return ret;
	}

	public boolean addMod(ModCandidateImpl mod) {
		for (ModCandidateImpl m : modsById.getOrDefault(mod.getId(), Collections.emptyList())) {
			if (m == mod || m.getVersion().equals(mod.getVersion())) {
				return false;
			}
		}

		if (selectedMods.containsKey(mod.getId())) return false;

		for (ModCandidateImpl m : addedMods) {
			if (m == mod || m.getId().equals(mod.getId()) && m.getVersion().equals(mod.getVersion())) {
				return false;
			}
		}

		addedMods.add(mod);

		for (ModCandidate m : mod.getContainedMods()) {
			addMod((ModCandidateImpl) m);
		}

		return true;
	}

	public boolean removeMod(ModCandidateImpl mod) {
		if (selectedMods.get(mod.getId()) == mod) return false; // already loaded

		if (!mod.getContainedMods().isEmpty()) { // also remove all mods that'd become orphaned (check if possible first, then apply)
			Set<ModCandidateImpl> modsToRemove = Collections.newSetFromMap(new IdentityHashMap<>());
			modsToRemove.add(mod);
			Queue<ModCandidateImpl> queue = new ArrayDeque<>();
			ModCandidateImpl parent = mod;

			do {
				for (ModCandidateImpl m : parent.getContainedMods()) {
					if ((m.getContainingMods().size() == 1 || modsToRemove.containsAll(m.getContainingMods())) // orphaned
							&& modsToRemove.add(m)) {
						if (selectedMods.get(m.getId()) == m) return false;
						queue.add(m);
					}
				}
			} while ((parent = queue.poll()) != null);

			for (ModCandidateImpl m : modsToRemove) {
				if (m != mod) removeMod0(m);
			}
		}

		return removeMod0(mod);
	}

	private boolean removeMod0(ModCandidateImpl mod) {
		String id = mod.getId();
		List<ModCandidateImpl> mods = modsById.get(id);
		boolean removed = mods != null && mods.remove(mod) // remove from candidates
				|| addedMods.remove(mod); // remove from pending additions if not already in candidates

		if (removed) {
			// remove parent refs
			for (ModCandidateImpl m : mod.getContainingMods()) {
				m.getContainedMods().remove(mod);
			}

			// remove child refs
			for (ModCandidateImpl m : mod.getContainedMods()) {
				m.getContainingMods().remove(mod);
			}

			// remove from sorted candidate list
			allModsSorted.remove(mod);

			// discard empty by-id refs
			if (mods.isEmpty()) modsById.remove(id);
		}

		return removed;
	}
}
