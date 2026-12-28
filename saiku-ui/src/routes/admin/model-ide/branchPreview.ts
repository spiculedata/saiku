/**
 * Pure projection of a `POST /rest/saiku/admin/model/diff` result onto the Model IDE's
 * branch preview (saiku#1428) — split out of `+page.svelte` for unit testing, same as
 * `cubeDiff.ts`.
 *
 * The endpoint answers in element-level changes (cubes, measures, dimensions/datasets,
 * levels/fields, each typed ADDED / REMOVED / RENAMED / MODIFIED). The preview panel
 * wants the reviewer's question answered: which cubes are new, which are gone, which
 * were renamed, and what changed inside the ones that stayed — plus the merge verdict
 * the endpoint already computed (`clean` = no saved file is left pointing at a removed
 * member; `breaking` = the change set contains a removal or rename).
 */

import type { ModelChangeWire, ModelDiffResult } from '$lib/api/modelDiff';

export interface RenamedCube {
	from: string;
	to: string;
}

export interface ChangedCube {
	cube: string;
	/** Element-level changes inside the cube, newest name first. */
	elements: { type: ModelChangeWire['type']; path: string }[];
}

export interface BranchPreview {
	addedCubes: string[];
	removedCubes: string[];
	renamedCubes: RenamedCube[];
	changedCubes: ChangedCube[];
	/** True when a removal or rename is present — a contract change, not necessarily unsafe. */
	breaking: boolean;
	/** True when no saved query/dashboard/app is left pointing at a removed member. */
	clean: boolean;
	brokenReferences: string[];
}

export function summariseModelDiff(result: ModelDiffResult): BranchPreview {
	const addedCubes: string[] = [];
	const removedCubes: string[] = [];
	const renamedCubes: RenamedCube[] = [];
	const changed = new Map<string, ChangedCube>();
	for (const change of result.changes) {
		if (change.kind !== 'CUBE') {
			continue;
		}
		if (change.type === 'ADDED') {
			addedCubes.push(change.path);
		} else if (change.type === 'REMOVED') {
			removedCubes.push(change.path);
		} else if (change.type === 'RENAMED') {
			renamedCubes.push({ from: change.fromName ?? '', to: change.toName ?? '' });
		} else if (change.type === 'MODIFIED') {
			// A cube's own signature changed (attribute churn). Nothing more specific to
			// show for the cube itself — it is not added, removed or renamed.
		}
	}
	for (const change of result.changes) {
		if (change.kind === 'CUBE') continue;
		const cube = change.cube;
		if (removedCubes.includes(cube) || renamedCubes.some((r) => r.to === cube)) continue;
		let entry = changed.get(cube);
		if (!entry) {
			entry = { cube, elements: [] };
			changed.set(cube, entry);
		}
		entry.elements.push({ type: change.type, path: change.path });
	}
	return {
		addedCubes,
		removedCubes,
		renamedCubes,
		changedCubes: [...changed.values()],
		// Computed locally from the change set (a removal or rename is contract-breaking
		// by definition) and OR-ed with the wire flag, so the verdict does not depend on
		// trusting one derived field.
		breaking: result.breaking || result.changes.some((c) => c.breaking),
		clean: result.clean,
		brokenReferences: result.brokenReferences.map((br) => br.describe)
	};
}

/** One line summarising the merge verdict, for the preview panel's headline. */
export function mergeVerdict(preview: BranchPreview): string {
	if (!preview.clean) {
		return `NOT safe to merge — ${preview.brokenReferences.length} saved reference(s) would break. Fix the model or update the files listed below.`;
	}
	if (preview.breaking) {
		return 'Safe to merge — nothing references the removed or renamed elements, but this is a contract change.';
	}
	return 'Safe to merge — no saved queries, dashboards or apps are affected.';
}
