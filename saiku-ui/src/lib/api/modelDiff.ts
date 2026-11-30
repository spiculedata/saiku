/*
 * Client for the semantic-model diff endpoint (`POST /rest/saiku/admin/model/diff`,
 * saiku#1434) — the backend the Model IDE's branch preview (saiku#1428) compares the
 * edited buffer against the saved copy with.
 *
 * Both sides go inline as `content`: the IDE has the model text in hand, and a `path`
 * side would widen the request into a server-file read the IDE never needs. The
 * repository reference-walk still runs on the server's own repository root, so a rename
 * that would orphan a saved tile shows up in the preview.
 *
 * A model that does not parse is a typed rejection (400, body `REASON: message`) — the
 * thrown Error carries the server's message so the caller can surface it next to the
 * linter's findings instead of a bare status code.
 */

const BASE = '/rest/saiku/admin/model/diff';

export type ModelChangeType = 'ADDED' | 'REMOVED' | 'RENAMED' | 'MODIFIED';
export type ModelElementKindWire = 'CUBE' | 'MEASURE' | 'DIMENSION' | 'LEVEL';

export interface ModelElementWire {
	kind: ModelElementKindWire;
	cube: string;
	container: string | null;
	name: string;
	displayPath: string;
}

export interface ModelChangeWire {
	type: ModelChangeType;
	kind: ModelElementKindWire;
	cube: string;
	/** Human-readable path of the surviving side (the new name for a rename). */
	path: string;
	fromName: string | null;
	toName: string | null;
	from: ModelElementWire | null;
	to: ModelElementWire | null;
	breaking: boolean;
}

export interface BrokenReferenceWire {
	file: string;
	location: string | null;
	kind: ModelElementKindWire;
	cube: string | null;
	dimension: string | null;
	name: string;
	reason: string;
	/** One-line description as the report renders it, e.g. `file — tile — [Measures].[X]`. */
	describe: string;
}

export interface ModelDiffResult {
	format: 'MONDRIAN_XML' | 'OSSIE_YAML';
	beforeName: string;
	afterName: string;
	changes: ModelChangeWire[];
	brokenReferences: BrokenReferenceWire[];
	filesScanned: number;
	affectedFiles: number;
	/** Merge signal: nothing in the repository is left pointing at a removed member. */
	clean: boolean;
	/** True when the change set contains a removal or rename (contract-breaking by definition). */
	breaking: boolean;
}

/**
 * Diff two raw model payloads. The names land in the report header; the preview names
 * both sides after the open file.
 */
export async function diffModelContents(
	before: string,
	after: string,
	name: string
): Promise<ModelDiffResult> {
	const res = await fetch(BASE, {
		method: 'POST',
		credentials: 'include',
		headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
		body: JSON.stringify({ before: { content: before, name }, after: { content: after, name } })
	});
	if (!res.ok) {
		throw new Error(await rejectionMessage(res));
	}
	return (await res.json()) as ModelDiffResult;
}

async function rejectionMessage(res: Response): Promise<string> {
	let detail = `model diff -> ${res.status}`;
	try {
		const text = await res.text();
		if (text.trim()) detail = text.trim();
	} catch {
		// Non-readable body — fall back to the bare status.
	}
	return detail;
}
