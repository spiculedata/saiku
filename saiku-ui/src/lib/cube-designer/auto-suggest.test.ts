/**
 * Unit tests for the schema-canvas join auto-suggest helper.
 *
 * `suggestJoins` proposes candidate join columns for a pair of tables on
 * the canvas; its output is consumed by `state.svelte.ts` when a dropped
 * table is automatically joined to peers, so a name-matching regression
 * silently creates the wrong join. These tests pin the heuristics directly.
 */
import { describe, it, expect } from 'vitest';
import { suggestJoins } from './auto-suggest.js';
import type { SchemaCanvasTable } from './types.js';

function table(name: string, columns: string[]): SchemaCanvasTable {
	return {
		id: `t-${name}`,
		schema: 'public',
		name,
		role: 'dimension',
		columns: columns.map((c) => ({ name: c, sqlType: 'INTEGER' })),
		position: { x: 0, y: 0 },
		groupId: null
	};
}

describe('suggestJoins', () => {
	it('suggests an exact column-name match on both sides', () => {
		const source = table('customer', ['id', 'name', 'region']);
		const target = table('region_lookup', ['region', 'label']);

		const out = suggestJoins(source, target);

		expect(out).toHaveLength(1);
		expect(out[0]).toMatchObject({
			sourceColumnName: 'region',
			targetColumnName: 'region',
			kind: 'inner',
			confidence: 'high'
		});
		expect(out[0].reason).toContain('region');
	});

	it('keeps the original column spelling for case-insensitive exact matches', () => {
		const source = table('customer', ['Customer_ID', 'name']);
		const target = table('orders', ['customer_id', 'total']);

		const out = suggestJoins(source, target);

		expect(out).toHaveLength(1);
		expect(out[0].sourceColumnName).toBe('Customer_ID');
		expect(out[0].targetColumnName).toBe('customer_id');
	});

	it('matches a foreign-key column to the target table name (forward direction)', () => {
		const source = table('sales', ['id', 'customers_id', 'amount']);
		const target = table('customers', ['id', 'name']);

		const out = suggestJoins(source, target);

		expect(out).toContainEqual(
			expect.objectContaining({
				sourceColumnName: 'customers_id',
				targetColumnName: 'id',
				confidence: 'high'
			})
		);
	});

	it('matches a foreign-key column when the target holds the FK (reverse direction)', () => {
		const source = table('customer', ['id', 'name']);
		const target = table('sales', ['id', 'customer_id', 'amount']);

		const out = suggestJoins(source, target);

		expect(out).toContainEqual(
			expect.objectContaining({
				sourceColumnName: 'id',
				targetColumnName: 'customer_id',
				confidence: 'high'
			})
		);
	});

	it('matches `<singular>_id` foreign keys against a plural table name', () => {
		// The helper singularises by stripping a trailing `s` — `regions` → `region`.
		const source = table('sales', ['id', 'region_id']);
		const target = table('regions', ['id', 'label']);

		const out = suggestJoins(source, target);

		expect(out).toContainEqual(
			expect.objectContaining({
				sourceColumnName: 'region_id',
				targetColumnName: 'id',
				confidence: 'high'
			})
		);
	});

	it('orders candidates with exact matches before foreign-key matches', () => {
		const source = table('sales', ['customer_id', 'region']);
		const target = table('customers', ['customer_id', 'id', 'region']);

		const out = suggestJoins(source, target);

		expect(out.length).toBeGreaterThanOrEqual(2);
		// The exact match (`customer_id` on both sides) must come first.
		expect(out[0]).toMatchObject({
			sourceColumnName: 'customer_id',
			targetColumnName: 'customer_id',
			confidence: 'high'
		});
		// Every later candidate must be the FK-named match, not a repeat.
		expect(out.slice(1)).not.toContainEqual(
			expect.objectContaining({
				sourceColumnName: 'customer_id',
				targetColumnName: 'customer_id'
			})
		);
	});

	it('does not duplicate a suggestion for the same column pair', () => {
		// `customer_id` qualifies as both an exact match and the FK pattern —
		// dedupe must keep a single suggestion per ordered column pair.
		const source = table('sales', ['customer_id']);
		const target = table('customer', ['customer_id']);

		const out = suggestJoins(source, target);

		const pairs = out.map((s) => `${s.sourceColumnName}=${s.targetColumnName}`);
		expect(new Set(pairs).size).toBe(pairs.length);
		expect(pairs).toContain('customer_id=customer_id');
	});

	it('returns no suggestions for tables sharing no relatable columns', () => {
		const source = table('orders', ['order_number', 'total']);
		const target = table('products', ['sku', 'label']);

		expect(suggestJoins(source, target)).toEqual([]);
	});
});
