import {callAgent, newRequestId} from '../native/agent';
import {beginFeedGeneration, completeFeedGeneration} from './native';
import {FeedGenerationError, feedGenerationFailure, prepareFeedGeneration, type FeedGenerationFailure, type GenerationInput} from './feedGeneration';

type FeedGenerationPayload = {attemptId: string; id: string; createdAt: number; input: GenerationInput};
type Receipt = {ok: true} | {ok: true; card: Record<string, unknown>; model: string} | FeedGenerationFailure;

export async function feedGenerationTask(data: FeedGenerationPayload): Promise<void> {
  if (!data || typeof data.attemptId !== 'string') return;
  const {attemptId} = data;
  let claimed = false;
  let receipt: Receipt;
  try {
    claimed = beginFeedGeneration(attemptId);
    if (!claimed) return;
    const prepared = await prepareFeedGeneration(
      data.input,
      {id: data.id, createdAt: data.createdAt},
      args => callAgent('generateUi', {...args, requestId: newRequestId()}),
      {
        compileProject: async ({presentationRef, entry, files, purpose, params, fallbackText}) => {
          const build = await callAgent<{
            state?: string;
            projectId?: string;
            projectRevision?: number;
            artifactKey?: string;
            presentationRef?: string;
            diagnostics?: {code?: string; message?: string} | null;
          }>('genui/builds/submit', {
            requestId: newRequestId(),
            presentationRef,
            expectedProjectRevision: 0,
            skipAutoPublish: true,
            project: {entry, files, purpose, reusable: true},
            ...(params ? {params} : {}),
            fallbackText,
          });
          if (build?.state !== 'compiled' || !build.projectId || !build.artifactKey || !build.projectRevision) {
            const msg = build?.diagnostics?.message || 'On-device NSH compilation failed for feed/generate.';
            throw new FeedGenerationError('COMPILE_FAILED', msg);
          }
          return {
            presentationRef: build.presentationRef || presentationRef,
            projectId: build.projectId,
            projectRevision: build.projectRevision,
            artifactKey: build.artifactKey,
          };
        },
        verifyProject: async ({projectId, projectRevision, artifactKey}) => {
          try {
            const existing = await callAgent<{artifactKey?: string}>('genui/projects/get', {
              projectId,
              projectRevision,
            });
            return typeof existing?.artifactKey === 'string' && existing.artifactKey === artifactKey;
          } catch {
            return false;
          }
        },
      },
    );
    receipt = data.input.kind === 'card' ? {ok: true} : {ok: true, card: prepared.card, model: prepared.model!};
  } catch (error) {
    if (!claimed) return;
    receipt = feedGenerationFailure(error);
  }
  try { completeFeedGeneration(attemptId, JSON.stringify(receipt)); }
  catch { /* Native attempt deadlines remain authoritative if its bridge has retired. */ }
}
