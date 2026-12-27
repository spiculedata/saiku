<script lang="ts">
	import { onMount, onDestroy } from 'svelte';
	import { browser } from '$app/env';
	import type * as Monaco from 'monaco-editor';
	import { theme } from '$lib/stores/theme.svelte';

	/**
	 * Side-by-side Monaco diff editor — the Model IDE's "compare with saved" view
	 * (saiku#1428): the committed model on the left (read-only), the pending edit on the
	 * right. Mirrors {@link MonacoEditor.svelte}'s conventions: dynamic `monaco-editor`
	 * import (keeps the package out of the SSR/Vitest `node` graph), theme tracking,
	 * external `original` and `modified` updates synced into their models with change suppression.
	 */
	interface Props {
		original: string;
		modified: string;
		language?: string;
		minHeight?: string;
		onChange?: (value: string) => void;
	}

	let { original, modified, language = 'mdx', minHeight = '260px', onChange }: Props = $props();

	let host: HTMLDivElement | null = null;
	let diffEditor: Monaco.editor.IStandaloneDiffEditor | null = null;
	let monacoMod: typeof Monaco | null = null;
	let suppressChange = false;
	// Plain locals assigned inside the async `onMount`; `mounted` is the rune dependency
	// that makes every effect below re-run after the editor exists (same reasoning as
	// MonacoEditor.svelte).
	let mounted = $state(false);

	function resolveTheme(): string {
		if (!browser) return 'vs-dark';
		const explicit = document.documentElement.getAttribute('data-theme');
		if (explicit === 'light') return 'vs';
		if (explicit === 'dark') return 'vs-dark';
		return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'vs-dark' : 'vs';
	}

	onMount(async () => {
		if (!browser || !host) return;
		const { configureMonacoWorkers } = await import('$lib/monaco/worker-env');
		configureMonacoWorkers();
		monacoMod = await import('monaco-editor');
		diffEditor = monacoMod.editor.createDiffEditor(host, {
			originalEditable: false,
			readOnly: false,
			automaticLayout: true,
			fontSize: 13,
			fontFamily:
				'ui-monospace, "SF Mono", Menlo, Monaco, Consolas, "Liberation Mono", "Courier New", monospace',
			minimap: { enabled: false },
			scrollbar: { vertical: 'auto', horizontal: 'auto' },
			wordWrap: 'on',
			renderSideBySide: true,
			theme: resolveTheme()
		});
		diffEditor.setModel({
			original: monacoMod.editor.createModel(original, language),
			modified: monacoMod.editor.createModel(modified, language)
		});
		diffEditor.getModifiedEditor().onDidChangeModelContent(() => {
			if (suppressChange || !diffEditor) return;
			onChange?.(diffEditor.getModifiedEditor().getValue());
		});
		mounted = true;
	});

	$effect(() => {
		// A save replaces the saved baseline while Compare remains open.
		if (!mounted || !monacoMod) return;
		const originalModel = diffEditor?.getOriginalEditor().getModel();
		if (originalModel && originalModel.getValue() !== original) {
			originalModel.setValue(original);
		}
		const model = diffEditor?.getModifiedEditor().getModel();
		if (model && model.getValue() !== modified) {
			suppressChange = true;
			model.setValue(modified);
			suppressChange = false;
		}
	});

	$effect(() => {
		const t = theme.theme;
		void t; // mark dependency
		if (monacoMod) {
			monacoMod.editor.setTheme(resolveTheme());
		}
	});

	onDestroy(() => {
		diffEditor?.getOriginalEditor().getModel()?.dispose();
		diffEditor?.getModifiedEditor().getModel()?.dispose();
		diffEditor?.dispose();
		diffEditor = null;
		monacoMod = null;
	});
</script>

<div
	class="w-full overflow-hidden rounded-sm border border-border"
	style="height: {minHeight}; min-height: {minHeight}"
	bind:this={host}
></div>
