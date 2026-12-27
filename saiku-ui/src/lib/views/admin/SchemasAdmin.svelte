<script lang="ts">
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { Button } from '$lib/components/ui';
	import { adminSchemas, type AdminSchema } from '$lib/api/admin';
	import { toasts } from '$lib/stores/toasts.svelte';
	import { i18n } from '$lib/stores/i18n.svelte';
	import ConfirmModal from '$lib/modals/ConfirmModal.svelte';
	import { FeedbackBanner, Skeleton } from '$lib/design-system';

	// saiku#1428: the Model IDE replaces this tab's upload editor. The list, Edit links and
	// Delete stay (deleting a schema file is not editing it); the name+XML upload modal is
	// retired — new schemas are created with the IDE's "New schema", edits happen in the
	// IDE. `adminSchemas.upload` itself remains: the Cube Designer still saves through it.
	let list = $state<AdminSchema[]>([]);
	let loading = $state(true);
	let error = $state<string | null>(null);
	let deleting = $state<AdminSchema | null>(null);

	async function refresh() {
		loading = true;
		error = null;
		try {
			list = await adminSchemas.list();
		} catch (e) {
			error = e instanceof Error ? e.message : String(e);
		} finally {
			loading = false;
		}
	}

	onMount(refresh);

	async function doDelete() {
		if (!deleting) return;
		try {
			await adminSchemas.remove(deleting.id ?? deleting.name);
			toasts.success('Deleted', deleting.name);
			deleting = null;
			await refresh();
		} catch (e) {
			toasts.danger('Delete failed', e instanceof Error ? e.message : String(e));
		}
	}
</script>

<div class="pane">
	<header class="mb-3 flex items-center justify-between">
		<h2>{i18n.t('admin.tabs.schemas')}</h2>
		<div class="flex gap-2">
			<Button onclick={() => goto('/admin/model-ide')}>Open Model IDE</Button>
		</div>
	</header>
	<div class="mb-3">
		<FeedbackBanner tone="info" size="sm">
			The schema upload editor is deprecated — create and edit schemas in the Model IDE, which adds
			autocomplete, validation and a branch preview against the saved copy.
		</FeedbackBanner>
	</div>
	{#if error}<p class="callout callout--danger">{error}</p>{/if}
	{#if loading}
		<Skeleton rows={4} variant="table" />
	{:else}
		<table class="data-grid">
			<thead><tr><th>Name</th><th>Path</th><th>Type</th><th></th></tr></thead>
			<tbody>
				{#each list as s}
					<tr>
						<td>{s.name}</td>
						<td>{s.path ?? ''}</td>
						<td>{s.type ?? ''}</td>
						<td class="data-grid__actions">
							<Button
								variant="outline"
								onclick={() => goto(`/admin/model-ide?open=${encodeURIComponent(s.name)}`)}
								>Edit</Button
							>
							<Button variant="destructive" onclick={() => (deleting = s)}>Delete</Button>
						</td>
					</tr>
				{/each}
				{#if list.length === 0}
					<tr><td colspan="4" class="data-grid__empty">No schemas.</td></tr>
				{/if}
			</tbody>
		</table>
	{/if}
</div>

<ConfirmModal
	title="Delete schema"
	message={`Delete schema "${deleting?.name ?? ''}"? Cubes bound to it will stop loading.`}
	confirmLabel="Delete"
	variant="danger"
	open={deleting !== null}
	onConfirm={doDelete}
	onCancel={() => (deleting = null)}
/>

<style>
	h2 {
		margin: 0;
	}
	/* .data-grid / .data-grid__actions / .data-grid__empty come from app.css */
</style>
