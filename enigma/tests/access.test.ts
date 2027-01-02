import { describe, it, expect } from 'vitest';
import { mayPass, startProblem } from '../src/lib/server/access';
import { flowTooltip } from '../src/lib/flowTooltip';
import { graphDepth } from '../src/lib/depth';

const basic = (text: string) => 'Basic ' + Buffer.from(text).toString('base64');

describe('access (saiku#2790)', () => {
	it('does not start with the default Saiku password or without its own, except as a demo', () => {
		expect(startProblem({})).toMatch(/SAIKU_PASS/);
		expect(startProblem({ SAIKU_PASS: 'admin', ENIGMA_PASSWORD: 'x' })).toMatch(/SAIKU_PASS/);
		expect(startProblem({ SAIKU_PASS: 's3cret' })).toMatch(/ENIGMA_PASSWORD/);
		expect(startProblem({ SAIKU_PASS: 's3cret', ENIGMA_PASSWORD: 'x' })).toBeNull();
		expect(startProblem({ ENIGMA_DEMO: 'true' })).toBeNull();
		expect(startProblem({ ENIGMA_DEMO: 'false' })).not.toBeNull();
	});

	it('lets only the configured user pass', () => {
		const env = { ENIGMA_USER: 'ann', ENIGMA_PASSWORD: 'p:w' };
		expect(mayPass(basic('ann:p:w'), env)).toBe(true);
		for (const header of [null, '', 'Basic', basic('ann:'), basic('ann:p'), basic('bob:p:w'), 'Bearer p:w']) {
			expect(mayPass(header, env)).toBe(false);
		}
		expect(mayPass(basic('enigma:undefined'), {})).toBe(false);
		expect(mayPass(null, { ENIGMA_DEMO: 'true' })).toBe(true);
	});
});

describe('flowTooltip', () => {
	it('escapes names from the warehouse', () => {
		const html = flowTooltip({ dataType: 'edge', data: { source: 'GB', target: '<img src=x> ', value: 1200 } });
		expect(html).toBe('GB → &lt;img src=x&gt;<br/><b>1,200</b> interests');
		expect(flowTooltip({ name: '"<b>\' & ' })).toBe('&quot;&lt;b&gt;&#39; &amp;');
	});
});

describe('graphDepth', () => {
	it('stays between 1 and 6', () => {
		const given = [null, '', 'x', '2', '2.9', '0', '-5', '1e9', 'Infinity'];
		expect(given.map(graphDepth)).toEqual([4, 4, 4, 2, 2, 1, 1, 6, 4]);
	});
});
