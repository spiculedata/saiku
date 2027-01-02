import { escapeHtml } from './format';

const number = new Intl.NumberFormat('en-GB');

/** Tooltip of the flow chart. ECharts inserts it as HTML, and the names come from the warehouse. */
export function flowTooltip(p: unknown): string {
	const param = p as { dataType?: string; data?: Record<string, unknown>; name?: string };
	if (param.dataType === 'edge') {
		const d = param.data as { source: string; target: string; value: number };
		return `${escapeHtml(d.source.trim())} → ${escapeHtml(d.target.trim())}<br/><b>${number.format(d.value)}</b> interests`;
	}
	return escapeHtml((param.name ?? '').trim());
}
