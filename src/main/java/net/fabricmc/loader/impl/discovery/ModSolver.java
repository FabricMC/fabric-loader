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

import java.math.BigInteger;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.sat4j.pb.IPBSolver;
import org.sat4j.pb.SolverFactory;
import org.sat4j.pb.tools.DependencyHelper;
import org.sat4j.pb.tools.INegator;
import org.sat4j.pb.tools.WeightedObject;
import org.sat4j.specs.ContradictionException;
import org.sat4j.specs.TimeoutException;

import net.fabricmc.loader.api.SemanticVersion;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.ModDependency.Kind;
import net.fabricmc.loader.api.metadata.ModLoadCondition;
import net.fabricmc.loader.api.metadata.version.VersionInterval;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
import net.fabricmc.loader.impl.FabricLoaderImpl.EvalResult;
import net.fabricmc.loader.impl.discovery.Explanation.ErrorKind;
import net.fabricmc.loader.impl.discovery.ResolutionContext.GatherResult;
import net.fabricmc.loader.impl.discovery.ResolutionContext.ModCandidateList;
import net.fabricmc.loader.impl.metadata.ModDependencyImpl;
import net.fabricmc.loader.impl.util.Expression;
import net.fabricmc.loader.impl.util.Expression.ClausesResult;
import net.fabricmc.loader.impl.util.Expression.Comparison;
import net.fabricmc.loader.impl.util.Expression.DynamicFunction;
import net.fabricmc.loader.impl.util.Expression.ExprClause;
import net.fabricmc.loader.impl.util.Expression.ExpressionEvaluateException;
import net.fabricmc.loader.impl.util.Expression.FunctionCall;
import net.fabricmc.loader.impl.util.Expression.Gate;
import net.fabricmc.loader.impl.util.SystemProperties;
import net.fabricmc.loader.impl.util.log.Log;
import net.fabricmc.loader.impl.util.log.LogCategory;
import net.fabricmc.loader.impl.util.version.SemanticVersionImpl;
import net.fabricmc.loader.impl.util.version.VersionPredicateParser;

final class ModSolver {
	static Result solve(ResolutionContext context) throws ContradictionException, TimeoutException, ModResolutionException, ExpressionEvaluateException {
		// build priority index

		Map<ModCandidateImpl, Integer> priorities = new IdentityHashMap<>(context.allModsSorted.size());

		for (int i = 0; i < context.allModsSorted.size(); i++) {
			priorities.put(context.allModsSorted.get(i), i);
		}

		// create and configure solver

		solverPrepTime = System.nanoTime();

		IPBSolver solver = SolverFactory.newDefaultOptimizer();

		int timeout = Integer.getInteger(SystemProperties.DEBUG_RESOLUTION_TIMEOUT, 60);
		if (timeout > 0) solver.setTimeout(timeout); // in seconds

		DependencyHelper<DomainObject, Explanation> dependencyHelper = createDepHelper(solver);

		setupSolver(context, priorities,
				false, null, false,
				dependencyHelper);

		// solve

		solveTime = System.nanoTime();

		boolean hasSolution = dependencyHelper.hasASolution();

		// check solution

		solutionFetchTime = System.nanoTime();

		if (hasSolution) {
			Collection<DomainObject> solution = dependencyHelper.getASolution();

			solutionAnalyzeTime = System.nanoTime();

			for (DomainObject obj : solution) {
				if (obj instanceof ModCandidateImpl) {
					ModResolver.selectMod((ModCandidateImpl) obj, context);
				} else {
					assert obj instanceof OptionalDepVar;
				}
			}

			dependencyHelper.reset();

			return Result.createSuccess();
		} else { // no solution
			Set<Explanation> reason = dependencyHelper.why();

			// gather all failed deps

			Set<ModDependency> failedDeps = Collections.newSetFromMap(new IdentityHashMap<>());
			List<Explanation> failedExplanations = new ArrayList<>();

			computeFailureCausesOptional(context, priorities,
					reason, dependencyHelper,
					failedDeps, failedExplanations);

			// find best solution with mod addition/removal

			fixSetupTime = System.nanoTime();

			Fix fix = computeFix(context, priorities,
					failedDeps, dependencyHelper);

			dependencyHelper.reset();

			return Result.createFailure(reason, failedExplanations, fix);
		}
	}

	static long solverPrepTime;
	static long solveTime;
	static long solutionFetchTime;
	static long solutionAnalyzeTime;
	static long fixSetupTime;

	static class Result {
		final boolean success;
		final Collection<Explanation> immediateReason;
		final Collection<Explanation> reason;
		final Fix fix; // may be null

		static Result createSuccess() {
			return new Result(true, null, null, null);
		}

		static Result createFailure(Collection<Explanation> immediateReason, Collection<Explanation> reason, Fix fix) {
			return new Result(false, immediateReason, reason, fix);
		}

		private Result(boolean success, Collection<Explanation> immediateReason, Collection<Explanation> reason, Fix fix) {
			this.success = success;
			this.immediateReason = immediateReason;
			this.reason = reason;
			this.fix = fix;
		}
	}

	private static void computeFailureCausesOptional(ResolutionContext context, Map<ModCandidateImpl, Integer> priorities,
			Set<Explanation> reason, DependencyHelper<DomainObject, Explanation> dependencyHelper,
			Set<ModDependency> failedDeps, List<Explanation> failedExplanations) throws ContradictionException, ExpressionEvaluateException, TimeoutException {
		dependencyHelper.reset();
		dependencyHelper = createDepHelper(dependencyHelper.getSolver()); // dependencyHelper.reset doesn't fully reset the dep helper

		setupSolver(context, priorities,
				true, null, false,
				dependencyHelper);

		if (dependencyHelper.hasASolution()) {
			Collection<DomainObject> solution = dependencyHelper.getASolution();
			Set<ModDependency> disabledDeps = new HashSet<>(); // DisableDepVar uses equality semantics, not identity

			for (DomainObject obj : solution) {
				if (obj instanceof DisableDepVar) {
					disabledDeps.add(((DisableDepVar) obj).dep);
				} else {
					assert obj instanceof ModCandidateImpl;
				}
			}

			// populate failedDeps with disabledDeps entries that are actually in use (referenced through non-optional mods)
			// record explanation for failed deps that capture the depending mod

			for (DomainObject obj : solution) {
				if (!(obj instanceof ModCandidateImpl)) continue;

				ModCandidateImpl mod = (ModCandidateImpl) obj;

				for (ModDependency dep : mod.getDependencies()) {
					if (disabledDeps.contains(dep)) {
						assert dep.getKind() == ModDependency.Kind.DEPENDS || dep.getKind() == ModDependency.Kind.BREAKS;

						failedDeps.add(dep);
						failedExplanations.add(new Explanation(dep.getKind() == ModDependency.Kind.DEPENDS ? ErrorKind.HARD_DEP : ErrorKind.NEG_HARD_DEP, mod, dep));
					}
				}
			}
		}
	}

	private static Fix computeFix(ResolutionContext context, Map<ModCandidateImpl, Integer> priorities,
			Set<ModDependency> failedDeps, DependencyHelper<DomainObject, Explanation> dependencyHelper) throws ContradictionException, ExpressionEvaluateException, TimeoutException {
		// group positive deps by mod id
		Map<String, Set<Collection<VersionPredicate>>> depsById = new HashMap<>();

		for (ModDependency dep : failedDeps) {
			if (dep.getKind() == ModDependency.Kind.DEPENDS) {
				depsById.computeIfAbsent(dep.getModId(), ignore -> new HashSet<>()).add(dep.getVersionRequirements());
			}
		}

		// add mods with unsatisfied deps as well so they can be replaced (remove+add)

		Set<String> modsWithOnlyOutboundDepFailures = new HashSet<>();

		for (ModCandidateImpl mod : context.allModsSorted) {
			if (!mod.getDependencies().isEmpty()
					&& !depsById.containsKey(mod.getId())
					&& !Collections.disjoint(mod.getDependencies(), failedDeps)) { // mod has unsatisfied deps
				depsById.computeIfAbsent(mod.getId(), ignore -> new HashSet<>()).add(Collections.singleton(VersionPredicateParser.getAny()));
				modsWithOnlyOutboundDepFailures.add(mod.getId());
			}
		}

		// add deps that didn't fail to find all relevant boundary versions to test

		for (ModCandidateImpl mod : context.allModsSorted) {
			for (ModDependency dep : mod.getDependencies()) {
				if (dep.getKind() != ModDependency.Kind.DEPENDS) continue;

				Set<Collection<VersionPredicate>> predicates = depsById.get(dep.getModId());

				if (predicates != null) {
					predicates.add(dep.getVersionRequirements());
				}
			}
		}

		// determine mod versions to try to add

		Map<String, List<AddModVar>> installableMods = new HashMap<>();

		for (Map.Entry<String, Set<Collection<VersionPredicate>>> entry : depsById.entrySet()) {
			String id = entry.getKey();
			boolean hadOnlyOutboundDepFailures = modsWithOnlyOutboundDepFailures.contains(id);

			// extract all version bounds (resulting version needs to be part of one of them)

			Set<VersionInterval> allIntervals = new HashSet<>();

			for (Collection<VersionPredicate> versionPredicates : entry.getValue()) {
				List<VersionInterval> intervals = Collections.emptyList();

				for (VersionPredicate v : versionPredicates) {
					intervals = VersionInterval.or(intervals, v.getInterval());
				}

				allIntervals.addAll(intervals);
			}

			if (allIntervals.isEmpty()) continue;

			// try to determine common version bounds, alternatively approximate (imprecise due to not knowing the real versions or which deps are really essential)

			VersionInterval commonInterval = null;
			boolean commonVersionInitialized = false;
			Set<Version> versions = new HashSet<>();

			for (VersionInterval interval : allIntervals) {
				if (commonInterval == null) {
					if (!commonVersionInitialized) { // initialize to first range, otherwise leave as empty range
						commonInterval = interval;
						commonVersionInitialized = true;
					}
				} else {
					commonInterval = interval.and(commonInterval);
				}

				versions.add(deriveVersion(interval));
			}

			List<AddModVar> out = installableMods.computeIfAbsent(id, ignore -> new ArrayList<>());

			if (commonInterval != null) {
				out.add(new AddModVar(id, deriveVersion(commonInterval), hadOnlyOutboundDepFailures));
			} else {
				for (Version version : versions) {
					out.add(new AddModVar(id, version, hadOnlyOutboundDepFailures));
				}
			}

			out.sort(Comparator.<AddModVar, Version>comparing(AddModVar::getVersion).reversed());
		}

		// check the determined solution

		fixSolveTime = System.nanoTime();

		dependencyHelper.reset();
		dependencyHelper = createDepHelper(dependencyHelper.getSolver()); // dependencyHelper.reset doesn't fully reset the dep helper

		setupSolver(context, priorities,
				false, installableMods, true,
				dependencyHelper);

		if (!dependencyHelper.hasASolution()) {
			Log.warn(LogCategory.RESOLUTION, "Unable to find a solution to fix the mod set, reason: %s", dependencyHelper.why());
			return null;
		}

		Map<String, ModCandidateImpl> activeMods = new HashMap<>();
		Map<ModCandidateImpl, InactiveReason> inactiveMods = new IdentityHashMap<>(context.allModsSorted.size());
		List<AddModVar> modsToAdd = new ArrayList<>();
		List<ModCandidateImpl> modsToRemove = new ArrayList<>();
		Map<AddModVar, List<ModCandidateImpl>> modReplacements = new HashMap<>();

		for (ModCandidateImpl mod : context.allModsSorted) {
			inactiveMods.put(mod, InactiveReason.UNKNOWN);
		}

		for (DomainObject obj : dependencyHelper.getASolution()) {
			if (obj instanceof ModCandidateImpl) {
				ModCandidateImpl mod = (ModCandidateImpl) obj;

				activeMods.put(mod.getId(), mod);
				inactiveMods.remove(mod);
			} else if (obj instanceof AddModVar) {
				AddModVar mod = (AddModVar) obj;
				List<ModCandidateImpl> replaced = new ArrayList<>();

				ModCandidateImpl selectedMod = context.selectedMods.get(obj.getId());
				if (selectedMod != null) replaced.add(selectedMod);

				List<ModCandidateImpl> mods = context.modsById.get(obj.getId());
				if (mods != null) replaced.addAll(mods);

				if (replaced.isEmpty()) {
					modsToAdd.add(mod);
				} else { // same id as mods picked previously -> replacement
					modReplacements.put(mod, replaced);

					for (ModCandidateImpl m : replaced) {
						inactiveMods.put(m, InactiveReason.TO_REPLACE);
					}
				}
			} else if (obj instanceof RemoveModVar) {
				boolean found = false;

				ModCandidateImpl mod = context.selectedMods.get(obj.getId());

				if (mod != null) {
					modsToRemove.add(mod);
					inactiveMods.put(mod, InactiveReason.TO_REMOVE);
					found = true;
				}

				List<ModCandidateImpl> mods = context.modsById.get(obj.getId());

				if (mods != null) {
					for (ModCandidateImpl m : mods) {
						if (m.isRoot()) {
							modsToRemove.add(m);
							inactiveMods.put(m, InactiveReason.TO_REMOVE);
							found = true;
						}
					}
				}

				assert found;
			} else if (obj instanceof GateDomainObject) {
				// ignore
			} else { // unexpected domainobj kind
				assert false : obj;
			}
		}

		// compute version intervals compatible with the active mod set for all mods to add

		for (Collection<AddModVar> mods : Arrays.asList(modsToAdd, modReplacements.keySet())) {
			for (AddModVar mod : mods) {
				List<VersionInterval> intervals = Collections.singletonList(VersionInterval.INFINITE);

				for (ModCandidateImpl m : activeMods.values()) {
					for (ModDependency dep : m.getDependencies()) {
						if (!dep.getModId().equals(mod.getId()) || dep.getKind().isSoft()) continue;

						if (dep.getKind().isPositive()) {
							intervals = VersionInterval.and(intervals, dep.getVersionIntervals());
						} else {
							intervals = VersionInterval.and(intervals, VersionInterval.not(dep.getVersionIntervals()));
						}
					}
				}

				mod.setVersionIntervals(intervals);
			}
		}

		// compute reasons for mods to be inactive

		inactiveModLoop: for (Map.Entry<ModCandidateImpl, InactiveReason> entry : inactiveMods.entrySet()) {
			if (entry.getValue() != InactiveReason.UNKNOWN) continue;

			ModCandidateImpl mod = entry.getKey();
			ModCandidateImpl active = activeMods.get(mod.getId());

			if (active != null) {
				if (context.allModsSorted.indexOf(mod) > context.allModsSorted.indexOf(active)) { // entry has lower prio (=higher index) than active
					if (mod.getVersion().equals(active.getVersion())) {
						entry.setValue(InactiveReason.SAME_ACTIVE);
					} else {
						assert mod.getVersion().compareTo(active.getVersion()) < 0;
						entry.setValue(InactiveReason.NEWER_ACTIVE);
					}
				} else {
					entry.setValue(InactiveReason.INCOMPATIBLE);
				}

				continue inactiveModLoop;
			}

			if (!mod.getContainingMods().isEmpty()) {
				boolean found = false;

				for (ModCandidateImpl m : mod.getContainingMods()) {
					if (activeMods.get(m.getId()) == m) {
						found = true;
						break;
					}
				}

				if (!found) {
					entry.setValue(InactiveReason.INACTIVE_PARENT);
					continue inactiveModLoop;
				}
			}
		}

		// TODO: test if the solution is actually valid?

		return new Fix(modsToAdd, modsToRemove, modReplacements, activeMods, inactiveMods);
	}

	static long fixSolveTime;

	private static Version deriveVersion(VersionInterval interval) {
		if (!interval.isSemantic()) {
			return interval.getMin() != null ? interval.getMin() : interval.getMax();
		}

		SemanticVersion v = (SemanticVersion) interval.getMin();

		if (v != null) { // min bound present
			if (!interval.isMinInclusive()) { // not inclusive, increment slightly
				String pr = v.getPrereleaseKey().orElse(null);
				int[] comps = ((SemanticVersionImpl) v).getVersionComponents();

				if (pr != null) { // has prerelease, add to increase
					pr = pr.isEmpty() ? "0" : pr.concat(".0");
				} else { // regular version only, increment patch and make least prerelease
					if (comps.length < 3) {
						comps = Arrays.copyOf(comps, comps.length + 1);
					}

					comps[comps.length - 1]++;
					pr = "";
				}

				v = new SemanticVersionImpl(comps, pr, null);
			}
		} else if ((v = (SemanticVersion) interval.getMax()) != null) { // max bound only
			if (!interval.isMaxInclusive()) { // not inclusive, decrement slightly
				String pr = v.getPrereleaseKey().orElse(null);
				int[] comps = ((SemanticVersionImpl) v).getVersionComponents();

				if (pr == null) { // no prerelease, use large pr segment
					pr = "zzzzzzzz";
				} else if (!pr.isEmpty()) { // non-empty prerelease present, decrement slightly or truncate
					int pos = pr.lastIndexOf('.') + 1;
					String suffix = pr.substring(pos);
					int val;
					char c;

					if (suffix.matches("\\d+") && (val = Integer.parseInt(suffix)) > 0) {
						pr = pr.substring(0, pos)+(val - 1);
					} else if (suffix.length() > 0 && ((c = suffix.charAt(suffix.length() - 1)) != '0' || suffix.length() >= 2)) {
						pr = pr.substring(0, pr.length() - 1);

						if (c == 'a') {
							pr += 'Z';
						} else if (c == 'A') {
							pr += '9';
						} else if (c != '0') {
							pr += c - 1;
						}
					} else {
						pr = pos > 0 ? pr.substring(0, pos - 1) : "";
					}
				} else { // empty prerelease, decrement version and strip prerelease
					pr = null;

					if (comps.length < 3) {
						comps = Arrays.copyOf(comps, 3);
					}

					for (int i = 2; i >= 0; i--) {
						if (comps[i] > 0) {
							comps[i]--;
							break;
						} else {
							comps[i] = 9999;
						}
					}
				}

				v = new SemanticVersionImpl(comps, pr, null);
			}
		} else { // unbounded
			v = new SemanticVersionImpl(new int[] { 1 }, null, null);
		}

		return v;
	}

	static class Fix {
		final Collection<AddModVar> modsToAdd;
		final Collection<ModCandidateImpl> modsToRemove;
		final Map<AddModVar, List<ModCandidateImpl>> modReplacements;
		final Map<String, ModCandidateImpl> activeMods;
		final Map<ModCandidateImpl, InactiveReason> inactiveMods;

		Fix(Collection<AddModVar> modsToAdd, Collection<ModCandidateImpl> modsToRemove, Map<AddModVar, List<ModCandidateImpl>> modReplacements,
				Map<String, ModCandidateImpl> activeMods, Map<ModCandidateImpl, InactiveReason> inactiveMods) {
			this.modsToAdd = modsToAdd;
			this.modsToRemove = modsToRemove;
			this.modReplacements = modReplacements;
			this.activeMods = activeMods;
			this.inactiveMods = inactiveMods;
		}
	}

	enum InactiveReason {
		INACTIVE_PARENT("inactive_parent"),
		INCOMPATIBLE("incompatible"),
		NEWER_ACTIVE("newer_active"),
		SAME_ACTIVE("same_active"),
		TO_REMOVE("to_remove"),
		TO_REPLACE("to_replace"),
		UNKNOWN("unknown"),
		WRONG_ENVIRONMENT("wrong_environment");

		final String id;

		InactiveReason(String id) {
			this.id = id;
		}
	}

	private static void setupSolver(ResolutionContext context, Map<ModCandidateImpl, Integer> priorities,
			boolean depDisableSim, Map<String, List<AddModVar>> installableMods, boolean removalSim,
			DependencyHelper<DomainObject, Explanation> dependencyHelper) throws ContradictionException, ExpressionEvaluateException {
		Map<String, DomainObject> dummies = new HashMap<>();
		Map<ModDependency, Map.Entry<DomainObject, Integer>> disabledDeps = depDisableSim ? new HashMap<>() : null;
		List<WeightedObject<DomainObject>> weightedObjects = new ArrayList<>();

		generatePreselectConstraints(context, priorities,
				depDisableSim, installableMods, removalSim,
				dummies, disabledDeps,
				dependencyHelper, weightedObjects);

		generateMainConstraints(context, priorities,
				depDisableSim, installableMods, removalSim,
				dummies, disabledDeps,
				dependencyHelper, weightedObjects);

		if (depDisableSim) {
			applyDisableDepVarWeights(disabledDeps, priorities.size(), weightedObjects);
		}

		@SuppressWarnings("unchecked")
		WeightedObject<DomainObject>[] weights = weightedObjects.toArray(new WeightedObject[0]);
		dependencyHelper.setObjectiveFunction(weights);
		//dependencyHelper.addWeightedCriterion(weightedObjects);
	}

	private static void generatePreselectConstraints(ResolutionContext context, Map<ModCandidateImpl, Integer> priorities,
			boolean depDisableSim, Map<String, List<AddModVar>> installableMods, boolean removalSim,
			Map<String, DomainObject> dummyMods, Map<ModDependency, Map.Entry<DomainObject, Integer>> disabledDeps,
			DependencyHelper<DomainObject, Explanation> dependencyHelper, List<WeightedObject<DomainObject>> weightedObjects) throws ContradictionException {
		boolean enableOptional = !depDisableSim && installableMods == null && !removalSim; // whether to enable optional mods (regular solve only, not for failure handling)
		List<DomainObject> suitableMods = new ArrayList<>();

		for (ModCandidateImpl mod : context.uniqueSelectedMods) {
			// add constraints for dependencies (skips deps that are already preselected outside depDisableSim)

			for (ModDependencyImpl dep : mod.getDependencies()) {
				if (!enableOptional && dep.getKind().isSoft()) continue;
				if (context.selectedMods.containsKey(dep.getModId())) continue;

				EvalResult condition = dep.partialEvaluateCondition(context.expressionFunctions, mod.getId());
				if (condition.isFalse()) continue; // condition is disabled

				List<ModCandidateImpl> available = context.modsById.get(dep.getModId());

				if (available != null) {
					for (ModCandidateImpl m : available) {
						if (ModResolver.depMatches(dep, m)) suitableMods.add(m);
					}
				}

				if (installableMods != null) {
					List<AddModVar> installable = installableMods.get(dep.getModId());

					if (installable != null) {
						for (DomainObject.Mod m : installable) {
							if (dep.matches(m.getVersion())) suitableMods.add(m);
						}
					}
				}

				if (suitableMods.isEmpty() && !depDisableSim) continue;

				if (!condition.hasValue) {
					// TODO: implement by adding to solver constraints
				}

				switch (dep.getKind()) {
				case DEPENDS:
					if (depDisableSim) {
						suitableMods.add(getCreateDisableDepVar(dep, disabledDeps));
					}

					dependencyHelper.clause(new Explanation(ErrorKind.PRESELECT_HARD_DEP, mod, dep), suitableMods.toArray(new DomainObject[0]));
					break;
				case RECOMMENDS:
					// this will prioritize greedy over non-greedy loaded mods, regardless of modPrioComparator due to the objective weights

					// only pull IF_RECOMMENDED or encompassing in
					for (Iterator<DomainObject> it = suitableMods.iterator(); it.hasNext(); ) {
						ModCandidateImpl m = (ModCandidateImpl) it.next();

						if (!m.enableGreedyLoad || m.getLoadCondition().ordinal() > ModLoadCondition.IF_RECOMMENDED.ordinal()) {
							it.remove();
						}
					}

					if (!suitableMods.isEmpty()) {
						suitableMods.add(getCreateDummy(dep.getModId(), OptionalDepVar::new, dummyMods, priorities.size(), weightedObjects));
						dependencyHelper.clause(new Explanation(ErrorKind.PRESELECT_SOFT_DEP, mod, dep), suitableMods.toArray(new DomainObject[0]));
					}

					break;
				case BREAKS:
					if (depDisableSim) {
						dependencyHelper.setTrue(getCreateDisableDepVar(dep, disabledDeps), new Explanation(ErrorKind.PRESELECT_NEG_HARD_DEP, mod, dep));
					} else {
						for (DomainObject match : suitableMods) {
							dependencyHelper.setFalse(match, new Explanation(ErrorKind.PRESELECT_NEG_HARD_DEP, mod, dep));
						}
					}

					break;
				case CONFLICTS:
					// TODO: soft negative dep?
					break;
				default:
					// ignore
				}

				suitableMods.clear();
			}

			if (removalSim) {
				int prio = priorities.size() + 10;

				if (installableMods != null) {
					prio += installableMods.getOrDefault(mod.getId(), Collections.emptyList()).size();

					List<AddModVar> installable = installableMods.get(mod.getId());
					if (installable != null) suitableMods.addAll(installable);
				}

				suitableMods.add(getCreateDummy(mod.getId(), RemoveModVar::new, dummyMods, prio, weightedObjects));
				suitableMods.add(mod);

				dependencyHelper.clause(new Explanation(ErrorKind.PRESELECT_FORCELOAD, mod.getId()), suitableMods.toArray(new DomainObject[0]));
				suitableMods.clear();
			}
		}
	}

	private static void generateMainConstraints(ResolutionContext context, Map<ModCandidateImpl, Integer> priorities,
			boolean depDisableSim, Map<String, List<AddModVar>> installableMods, boolean removalSim,
			Map<String, DomainObject> dummyMods, Map<ModDependency, Map.Entry<DomainObject, Integer>> disabledDeps,
			DependencyHelper<DomainObject, Explanation> dependencyHelper, List<WeightedObject<DomainObject>> weightedObjects) throws ContradictionException, ExpressionEvaluateException {
		boolean enableOptional = !depDisableSim && installableMods == null && !removalSim; // whether to enable optional mods (regular solve only, not for failure handling)
		List<DomainObject> suitableMods = new ArrayList<>();

		for (ModCandidateImpl mod : context.allModsSorted) {
			// add constraints for dependencies

			for (ModDependencyImpl dep : mod.getDependencies()) {
				if (!enableOptional && dep.getKind().isSoft()) continue;

				EvalResult condition = dep.partialEvaluateCondition(context.expressionFunctions, mod.getId());

				if (condition.isFalse()) {
					continue; // condition is disabled
				}

				suitableMods.clear();
				GatherResult res = context.gatherMatchingMods(dep, installableMods, removalSim, suitableMods);

				if (res != GatherResult.UNKNOWN) { // loadability determination already available
					if (!res.success && !dep.getKind().isSoft()) { // a hard dep failed
						if (res.presel) { // match in preselected (against BREAKS dep)
							if (depDisableSim) {
								dependencyHelper.setTrue(getCreateDisableDepVar(dep, disabledDeps), new Explanation(ErrorKind.HARD_DEP, mod, dep));
							} else {
								dependencyHelper.setFalse(mod, new Explanation(ErrorKind.HARD_DEP_INCOMPATIBLE_PRESELECTED, mod, dep));
							}
						} else { // no candidate (only DEPENDS can fail here, BREAKS is always happy without candidates)
							assert dep.getKind() == Kind.DEPENDS;
							assert suitableMods.isEmpty();

							if (depDisableSim) {
								dependencyHelper.implication(mod).implies(getCreateDisableDepVar(dep, disabledDeps)).named(new Explanation(ErrorKind.HARD_DEP, mod, dep));
							} else {
								dependencyHelper.setFalse(mod, new Explanation(ErrorKind.HARD_DEP_NO_CANDIDATE, mod, dep));
							}
						}
					}

					continue;
				}

				assert !suitableMods.isEmpty();

				DomainObject[] implication;

				if (!condition.hasValue) {
					implication = new DomainObject[] { mod, addExpression(condition.expression, context, dependencyHelper) };
				} else {
					implication = new DomainObject[] { mod };
				}

				switch (dep.getKind()) {
				case DEPENDS: // strong dep
					if (depDisableSim) {
						suitableMods.add(getCreateDisableDepVar(dep, disabledDeps));
					}

					dependencyHelper.implication(implication).implies(suitableMods.toArray(new DomainObject[0])).named(new Explanation(ErrorKind.HARD_DEP, mod, dep));
					break;
				case RECOMMENDS: // soft dep
					// this will prioritize greedy over non-greedy loaded mods, regardless of modPrioComparator due to the objective weights

					// only pull IF_RECOMMENDED or encompassing in
					for (Iterator<DomainObject> it = suitableMods.iterator(); it.hasNext(); ) {
						ModCandidateImpl m = (ModCandidateImpl) it.next();

						if (!m.enableGreedyLoad || m.getLoadCondition().ordinal() > ModLoadCondition.IF_RECOMMENDED.ordinal()) {
							it.remove();
						}
					}

					if (!suitableMods.isEmpty()) {
						suitableMods.add(getCreateDummy(dep.getModId(), OptionalDepVar::new, dummyMods, priorities.size(), weightedObjects));
						dependencyHelper.implication(implication).implies(suitableMods.toArray(new DomainObject[0])).named(new Explanation(ErrorKind.SOFT_DEP, mod, dep));
					}

					break;
				case BREAKS: // strong negative dep
					if (depDisableSim) {
						DomainObject var = getCreateDisableDepVar(dep, disabledDeps);

						for (DomainObject match : suitableMods) {
							dependencyHelper.implication(implication).implies(new NegatedDomainObject(match), var).named(new Explanation(ErrorKind.NEG_HARD_DEP, mod, dep));
						}
					} else {
						for (DomainObject match : suitableMods) {
							dependencyHelper.implication(implication).impliesNot(match).named(new Explanation(ErrorKind.NEG_HARD_DEP, mod, dep));
						}
					}

					break;
				case CONFLICTS:
					// TODO: soft negative dep?
					break;
				default:
					// ignore
				}
			}

			// add constraints to select greedy nested mods (ALWAYS or IF_POSSIBLE)
			// add constraints to restrict nested mods to selected parents

			if (!mod.isRoot()) { // nested mod
				if (mod.enableGreedyLoad && mod.getLoadCondition() == ModLoadCondition.ALWAYS) { // required with parent
					Explanation explanation = new Explanation(ErrorKind.NESTED_FORCELOAD, mod.getContainingMods().iterator().next(), mod.getId()); // FIXME: this applies to all parents
					DomainObject[] siblings = context.modsById.get(mod.getId()).toArray(new DomainObject[0]);

					if (isAnyParentSelected(mod, context.selectedMods)) {
						dependencyHelper.clause(explanation, siblings);
					} else {
						for (ModCandidateImpl parent : mod.getContainingMods()) {
							dependencyHelper.implication(parent).implies(siblings).named(explanation);
						}
					}
				}

				// require parent to be selected with the nested mod

				if (!isAnyParentSelected(mod, context.selectedMods)) {
					dependencyHelper.implication(mod).implies(mod.getContainingMods().toArray(new DomainObject[0])).named(new Explanation(ErrorKind.NESTED_REQ_PARENT, mod));
				}
			}

			// add weights if potentially needed (choice between multiple mods or dummies)

			if (!mod.isRoot() || mod.getLoadCondition() != ModLoadCondition.ALWAYS || context.modsById.get(mod.getId()).size() > 1) {
				int prio = priorities.get(mod);
				BigInteger weight;

				if (!mod.enableGreedyLoad || mod.getLoadCondition().ordinal() > ModLoadCondition.IF_POSSIBLE.ordinal()) { // non-greedy (optional)
					weight = TWO.pow(prio + 1);
				} else { // greedy
					weight = TWO.pow(context.allModsSorted.size() - prio).negate();
				}

				weightedObjects.add(WeightedObject.newWO(mod, weight));
			}
		}

		suitableMods.clear();

		// add constraints to force-load root mods (ALWAYS only, IF_POSSIBLE is being handled through negative weight later)
		// add single mod per id constraints

		for (Map.Entry<String, List<ModCandidateImpl>> entry : context.modsById.entrySet()) {
			String id = entry.getKey();
			List<ModCandidateImpl> variants = entry.getValue();

			// check for already selected mod with same id (usually involves provided mods)

			ModCandidateImpl selMod = context.selectedMods.get(id);

			if (selMod != null) {
				List<ModCandidateImpl> newVariants = new ArrayList<>(variants.size() + 1);

				if (ModResolver.hasExclusiveId(selMod, id)) {
					for (ModCandidateImpl mod : variants) {
						if (ModResolver.hasExclusiveId(mod, id)) {
							dependencyHelper.setFalse(mod, new Explanation(ErrorKind.UNIQUE_ID_OTHER_PRESELECTD, id));
						} else {
							newVariants.add(mod);
						}
					}

					if (newVariants.isEmpty()) continue;
				} else {
					newVariants.addAll(variants);
				}

				newVariants.add(selMod);
				variants = newVariants;
			}

			ModCandidateImpl firstMod = variants.get(0);

			// force-load root mod

			if (variants.size() == 1 && !removalSim) { // trivial case, others are handled by multi-variant impl
				if (firstMod.isRoot() && firstMod.enableGreedyLoad && firstMod.getLoadCondition() == ModLoadCondition.ALWAYS) {
					dependencyHelper.setTrue(firstMod, new Explanation(ErrorKind.ROOT_FORCELOAD_SINGLE, firstMod));
				}
			} else { // complex case, potentially multiple variants
				boolean isRequired = false;

				for (ModCandidateImpl mod : variants) {
					if (mod.isRoot() && mod.enableGreedyLoad && mod.getLoadCondition() == ModLoadCondition.ALWAYS) {
						isRequired = true;
						break;
					}
				}

				if (isRequired) {
					if (removalSim) {
						int prio = priorities.size() + 10;
						if (installableMods != null) prio += installableMods.getOrDefault(id, Collections.emptyList()).size();

						suitableMods.add(getCreateDummy(id, RemoveModVar::new, dummyMods, prio, weightedObjects));
					}

					if (installableMods != null) {
						List<AddModVar> installable = installableMods.get(id);
						if (installable != null) suitableMods.addAll(installable);
					}

					suitableMods.addAll(variants);

					dependencyHelper.clause(new Explanation(ErrorKind.ROOT_FORCELOAD, id), suitableMods.toArray(new DomainObject[0]));
					suitableMods.clear();
				}
			}

			// single mod per id constraint

			for (ModCandidateImpl mod : variants) {
				if (ModResolver.hasExclusiveId(mod, id)) suitableMods.add(mod); // id needs to be unique for the mod
			}

			if (installableMods != null) {
				List<AddModVar> installable = installableMods.get(id);

				if (installable != null && !installable.isEmpty()) {
					suitableMods.addAll(installable);

					ModCandidateImpl mod = context.selectedMods.get(id);
					if (mod != null) suitableMods.add(mod);
				}
			}

			if (suitableMods.size() > 1 // multiple options
					|| enableOptional && firstMod.enableGreedyLoad && firstMod.getLoadCondition() == ModLoadCondition.IF_POSSIBLE && firstMod.getId().equals(id)) { // optional greedy loading (actual mod only, not for extra provides entries)
				dependencyHelper.atMost(1, suitableMods.toArray(new DomainObject[0])).named(new Explanation(ErrorKind.UNIQUE_ID, id));
			}

			suitableMods.clear();
		}

		// add weights and missing unique id constraints for installable mods

		if (installableMods != null) {
			for (List<AddModVar> variants : installableMods.values()) {
				String id = variants.get(0).getId();
				boolean isReplacement = context.modsById.containsKey(id);

				if (!isReplacement) { // no single mod per id constraint created yet
					suitableMods.addAll(variants);

					ModCandidateImpl selectedMod = context.selectedMods.get(id);
					if (selectedMod != null) suitableMods.add(selectedMod);

					if (suitableMods.size() > 1) {
						dependencyHelper.atMost(1, suitableMods.toArray(new DomainObject[0])).named(new Explanation(ErrorKind.UNIQUE_ID, id));
					}

					suitableMods.clear();
				}

				for (int i = 0; i < variants.size(); i++) {
					AddModVar mod = variants.get(i);
					int weight = priorities.size() + 4 + i;
					if (isReplacement) weight += 3;
					if (mod.hadOnlyOutboundDepFailures) weight++;

					weightedObjects.add(WeightedObject.newWO(mod, TWO.pow(weight)));
				}
			}
		}
	}

	private static final BigInteger TWO = BigInteger.valueOf(2);

	private static DependencyHelper<DomainObject, Explanation> createDepHelper(IPBSolver solver) {
		DependencyHelper<DomainObject, Explanation> ret = new DependencyHelper<>(solver); // new LexicoHelper<>(solver)
		ret.setNegator(negator);

		return ret;
	}

	private static DomainObject getCreateDummy(String id, Function<String, DomainObject> supplier, Map<String, DomainObject> duplicateMap, int modCount, List<WeightedObject<DomainObject>> weightedObjects) {
		DomainObject ret = duplicateMap.get(id);
		if (ret != null) return ret;

		ret = supplier.apply(id);
		int weight = modCount + 2;
		weightedObjects.add(WeightedObject.newWO(ret, TWO.pow(weight)));

		return ret;
	}

	private static DomainObject getCreateDisableDepVar(ModDependency dep, Map<ModDependency, Map.Entry<DomainObject, Integer>> duplicateMap) {
		Map.Entry<DomainObject, Integer> entry = duplicateMap.computeIfAbsent(dep, d -> new AbstractMap.SimpleEntry<>(new DisableDepVar(d), 0));
		entry.setValue(entry.getValue() + 1);

		return entry.getKey();
	}

	private static void applyDisableDepVarWeights(Map<ModDependency, Map.Entry<DomainObject, Integer>> map, int modCount, List<WeightedObject<DomainObject>> weightedObjects) {
		BigInteger baseWeight = TWO.pow(modCount + 3);

		for (Map.Entry<DomainObject, Integer> entry : map.values()) {
			int count = entry.getValue();
			weightedObjects.add(WeightedObject.newWO(entry.getKey(), count > 1 ? baseWeight.multiply(BigInteger.valueOf(count)) : baseWeight));
		}
	}

	/**
	 * Generate a domain object representing the given expression.
	 *
	 * <p>This takes a partially evaluated expression and turns it into SAT solver clauses to handle any remaining
	 * functions whose result is only known as part of the solution itself. One example is mod(id) which may evaluate to
	 * true if the mod is part of the active mod set. It is both input and output of the solver.
	 */
	private static DomainObject addExpression(Expression expression, ResolutionContext context, DependencyHelper<DomainObject, Explanation> dependencyHelper) throws ContradictionException, ExpressionEvaluateException {
		ClausesResult clauseContainer = expression.toClauses();
		Map<Gate, GateDomainObject> gateMap = new IdentityHashMap<>();
		GateDomainObject ret = new GateDomainObject(context.nextGateId++);
		gateMap.put(clauseContainer.getResultGate(), ret);

		for (ExprClause clause : clauseContainer.getClauses()) {
			List<Object> terms = clause.getTerms();
			DomainObject[] lhs = new DomainObject[terms.size()];

			for (int i = 0; i < terms.size(); i++) {
				Object term = terms.get(i);

				if (term instanceof FunctionCall) {
					FunctionCall fc = (FunctionCall) term;
					String name = fc.getFunction();
					DynamicFunction function = context.expressionFunctions.get(name);
					if (function == null) throw new ExpressionEvaluateException("unknown function: "+name);

					Object res = Expression.evaluateFunction(function, fc.getArgs().toArray(), true);
					if (!function.isPartialResult(res)) throw new IllegalStateException("encountered non-partial function result which should have been processed earlier");

					DomainObject obj;

					switch (name) {
					case "mod": {
						List<DomainObject> candidates = ((ModCandidateList) res).candidates;

						if (candidates.size() == 1) {
							obj = candidates.get(0);
						} else {
							obj = new GateDomainObject(context.nextGateId++);
							dependencyHelper.disjunction(candidates.toArray(new DomainObject[0])).implies(obj);
						}

						break;
					}
					default:
						throw new ExpressionEvaluateException("function not implemented for partial evaluation: "+name);
					}

					if (fc.isInverted()) {
						obj = new NegatedDomainObject(obj);
					}

					lhs[i] = obj;
				} else if (term instanceof Comparison) {
					// TODO: implement by expanding the contained function and checking each possible value
					throw new UnsupportedOperationException();
				} else if (term instanceof Gate) {
					Gate gate = (Gate) term;
					GateDomainObject gateObj = gateMap.get(gate);

					if (gateObj == null) {
						gateObj = new GateDomainObject(context.nextGateId++);
						gateMap.put(gate, gateObj);
					}

					lhs[i] = gateObj;
				} else {
					throw new UnsupportedOperationException("unknown term: "+term);
				}
			}

			GateDomainObject rhs = gateMap.get(clause.getGate());

			if (rhs == null) {
				rhs = new GateDomainObject(context.nextGateId++);
				gateMap.put(clauseContainer.getResultGate(), ret);
			}

			dependencyHelper.implication(lhs).implies(rhs);
		}

		return ret;
	}

	private static final class OptionalDepVar implements DomainObject {
		private final String id;

		OptionalDepVar(String id) {
			this.id = id;
		}

		@Override
		public String getId() {
			return id;
		}

		@Override
		public String toString() {
			return "optionalDep:"+getId();
		}
	}

	private static final class DisableDepVar implements DomainObject {
		final ModDependency dep;

		DisableDepVar(ModDependency dep) {
			this.dep = dep;
		}

		@Override
		public String getId() {
			return dep.getModId();
		}

		@Override
		public String toString() {
			return "disableDep:"+dep;
		}
	}

	static final class AddModVar implements DomainObject.Mod {
		private final String id;
		private final Version version;
		final boolean hadOnlyOutboundDepFailures;
		private List<VersionInterval> versionIntervals;

		AddModVar(String id, Version version, boolean hadOnlyOutboundDepFailures) {
			this.id = id;
			this.version = version;
			this.hadOnlyOutboundDepFailures = hadOnlyOutboundDepFailures;
		}

		@Override
		public String getId() {
			return id;
		}

		@Override
		public Version getVersion() {
			return version;
		}

		public List<VersionInterval> getVersionIntervals() {
			return versionIntervals;
		}

		void setVersionIntervals(List<VersionInterval> versionIntervals) {
			this.versionIntervals = versionIntervals;
		}

		@Override
		public String toString() {
			return String.format("add:%s %s (%s)", id, version, versionIntervals);
		}
	}

	private static final class RemoveModVar implements DomainObject {
		private final String id;

		RemoveModVar(String id) {
			this.id = id;
		}

		@Override
		public String getId() {
			return id;
		}

		@Override
		public String toString() {
			return "remove:"+getId();
		}
	}

	private static final class NegatedDomainObject implements DomainObject {
		private final DomainObject obj;

		NegatedDomainObject(DomainObject obj) {
			this.obj = obj;
		}

		@Override
		public String getId() {
			return obj.getId();
		}

		@Override
		public String toString() {
			return "!"+obj;
		}
	}

	/**
	 * Helper variable for efficiently implementing logic expressions.
	 */
	private static final class GateDomainObject implements DomainObject {
		private final int id;

		GateDomainObject(int id) {
			this.id = id;
		}

		@Override
		public String getId() {
			return Integer.toString(id);
		}

		@Override
		public String toString() {
			return String.format("gate%d", id);
		}
	}

	private static final INegator negator = new INegator() {
		@Override
		public Object unNegate(Object thing) {
			return ((NegatedDomainObject) thing).obj;
		}

		@Override
		public boolean isNegated(Object thing) {
			return thing instanceof NegatedDomainObject;
		}
	};

	static boolean isAnyParentSelected(ModCandidateImpl mod, Map<String, ModCandidateImpl> selectedMods) {
		for (ModCandidateImpl parentMod : mod.getContainingMods()) {
			if (selectedMods.get(parentMod.getId()) == parentMod) return true;
		}

		return false;
	}

	static boolean hasAllDepsSatisfied(ModCandidateImpl mod, Map<String, ModCandidateImpl> mods) {
		for (ModDependency dep : mod.getDependencies()) {
			if (dep.getKind() == ModDependency.Kind.DEPENDS) {
				ModCandidateImpl m = mods.get(dep.getModId());
				if (m == null || !ModResolver.depMatches(dep, m)) return false;
			} else if (dep.getKind() == ModDependency.Kind.BREAKS) {
				ModCandidateImpl m = mods.get(dep.getModId());
				if (m != null && ModResolver.depMatches(dep, m)) return false;
			}
		}

		return true;
	}
}
