import { describe, expect, it } from 'vitest';
import { buildCellsetDigest } from './cellsetDigest';
import type { QueryResult } from './query';

describe('buildCellsetDigest', () => {
	it('stays under the limit of the server for a very wide table (saiku#2795)', () => {
		const row = (type: string) =>
			Array.from({ length: 400 }, () => ({ type, value: '1,234,567.89' }));
		const cellset = [row('COLUMN_HEADER'), ...Array.from({ length: 50 }, () => row('DATA_CELL'))];
		const digest = buildCellsetDigest({ cellset } as unknown as QueryResult);
		expect(digest.length).toBeLessThan(60_000);
		expect(digest).toContain('Shortened');
		const rows = digest.split('\n').filter((line) => line.startsWith('| 1'));
		expect(rows.length).toBeGreaterThan(1);
		for (const line of rows) expect(line.endsWith('|')).toBe(true);
	});

	it('leaves an ordinary table whole', () => {
		const cellset = [
			[{ type: 'COLUMN_HEADER', value: 'Sales' }],
			[{ type: 'DATA_CELL', value: '5' }]
		];
		const digest = buildCellsetDigest({ cellset } as unknown as QueryResult);
		expect(digest).toContain('| 5 |');
		expect(digest).not.toContain('Shortened');
	});
});
