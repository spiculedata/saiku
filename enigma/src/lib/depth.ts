export const DEFAULT_DEPTH = 4;
export const MAX_DEPTH = 6;

/** The `depth` of a graph request, as a whole number from 1 to {@link MAX_DEPTH}. */
export function graphDepth(param: string | null): number {
	const depth = param === null || param.trim() === '' ? DEFAULT_DEPTH : Math.trunc(Number(param));
	return Number.isFinite(depth) ? Math.min(Math.max(depth, 1), MAX_DEPTH) : DEFAULT_DEPTH;
}
