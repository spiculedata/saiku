/*
 * Branch-preview summary tests (#1428): the pure projection the Model IDE renders from a
 * model-diff report — cubes added/removed/renamed, element-level changes grouped inside
 * the surviving cubes, broken references flattened to display lines, and the merge
 * verdict wording for the three outcomes (not clean / breaking but clean / fully clean).
 */
import { describe, expect, test } from 'vitest';
import type { ModelDiffResult } from '$lib/api/modelDiff';
import { mergeVerdict, summariseModelDiff } from './branchPreview';

function result(overrides: Partial<ModelDiffResult>): ModelDiffResult {
	return {
		format: 'MONDRIAN_XML',
		beforeName: 'Foodmart',
		afterName: 'Foodmart',
		changes: [],
		brokenReferences: [],
		filesScanned: 0,
		affectedFiles: 0,
		clean: true,
		breaking: false,
		...overrides
	};
}

function cubeChange(
	type: 'ADDED' | 'REMOVED' | 'RENAMED' | 'MODIFIED',
	path: string,
	fromName: string | null = null,
	toName: string | null = null
) {
	return {
		type,
		kind: 'CUBE' as const,
		cube: path,
		path,
		fromName,
		toName,
		from: null,
		to: null,
		breaking: type === 'REMOVED' || type === 'RENAMED'
	};
}

describe('summariseModelDiff', () => {
	test('no changes: empty preview, clean verdict', () => {
		const p = summariseModelDiff(result({}));
		expect(p.addedCubes).toEqual([]);
		expect(p.removedCubes).toEqual([]);
		expect(p.renamedCubes).toEqual([]);
		expect(p.changedCubes).toEqual([]);
		expect(p.brokenReferences).toEqual([]);
		expect(mergeVerdict(p)).toContain('Safe to merge');
	});

	test('cubes added, removed and renamed land in their own buckets', () => {
		const p = summariseModelDiff(
			result({
				changes: [
					cubeChange('ADDED', 'New Cube'),
					cubeChange('REMOVED', 'Warehouse and Sales'),
					cubeChange('RENAMED', 'Store Sales', 'Store Sales', 'Store Sales 2'),
					cubeChange('MODIFIED', 'Store Sales')
				]
			})
		);
		expect(p.addedCubes).toEqual(['New Cube']);
		expect(p.removedCubes).toEqual(['Warehouse and Sales']);
		expect(p.renamedCubes).toEqual([{ from: 'Store Sales', to: 'Store Sales 2' }]);
		// A MODIFIED cube reports nothing beyond its bucket — no fake element list.
		expect(p.changedCubes).toEqual([]);
		// Breaking is computed from the change set: a removal and a rename are present.
		expect(p.breaking).toBe(true);
		expect(p.clean).toBe(true);
	});

	test('element-level changes group inside their cube; members of removed cubes are skipped', () => {
		const p = summariseModelDiff(
			result({
				changes: [
					// The engine emits the cube removal AND its members' removals; the
					// members belong to the removal line, not to a "changed cube" entry.
					cubeChange('REMOVED', 'Warehouse and Sales'),
					{
						type: 'REMOVED',
						kind: 'MEASURE',
						cube: 'Store Sales',
						path: 'Store Sales / Unit Sales',
						fromName: 'Unit Sales',
						toName: null,
						from: null,
						to: null,
						breaking: true
					},
					{
						type: 'ADDED',
						kind: 'LEVEL',
						cube: 'Store Sales',
						path: 'Store Sales / Store / Store City',
						fromName: null,
						toName: 'Store City',
						from: null,
						to: null,
						breaking: false
					},
					// A measure inside a REMOVED cube belongs to the removal, not to a
					// "changed cube" line — the cube itself already carries the news.
					{
						type: 'REMOVED',
						kind: 'MEASURE',
						cube: 'Warehouse and Sales',
						path: 'Warehouse and Sales / Units',
						fromName: 'Units',
						toName: null,
						from: null,
						to: null,
						breaking: true
					}
				]
			})
		);
		expect(p.removedCubes).toEqual(['Warehouse and Sales']);
		expect(p.changedCubes).toEqual([
			{
				cube: 'Store Sales',
				elements: [
					{ type: 'REMOVED', path: 'Store Sales / Unit Sales' },
					{ type: 'ADDED', path: 'Store Sales / Store / Store City' }
				]
			}
		]);
	});

	test('broken references flatten to their report lines and flip the verdict', () => {
		const p = summariseModelDiff(
			result({
				clean: false,
				affectedFiles: 1,
				brokenReferences: [
					{
						file: 'homes/admin/x.saikudash',
						location: 'tile-kpi',
						kind: 'MEASURE',
						cube: 'Store Sales',
						dimension: null,
						name: 'Unit Sales',
						reason: 'measure no longer exists in the cube',
						describe:
							'homes/admin/x.saikudash — tile-kpi — [Measures].[Unit Sales] (measure no longer exists in the cube)'
					}
				]
			})
		);
		expect(p.brokenReferences).toEqual([
			'homes/admin/x.saikudash — tile-kpi — [Measures].[Unit Sales] (measure no longer exists in the cube)'
		]);
		expect(mergeVerdict(p)).toContain('NOT safe to merge');
	});

	test('a rename with nothing left behind is breaking but still mergeable', () => {
		const p = summariseModelDiff(
			result({ changes: [cubeChange('RENAMED', 'Store Sales', 'Store Sales', 'Store 2')] })
		);
		expect(mergeVerdict(p)).toContain('contract change');
	});
});
