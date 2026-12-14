import type {AssistantConnection} from './assistantConnection';

export type KeyKind = 'openai' | 'custom';
export type Protocol = 'responses' | 'chat';
export type Service = {id: string; kind: KeyKind; host: string; protocol: Protocol; activeModel: string};
export type ConnectionSnapshot = {connection: AssistantConnection; services: Service[]};
export type ServiceForm = {kind: KeyKind; protocol: Protocol; baseUrl: string; model: string};

export function keyMetadata(form: ServiceForm) {
  if (form.kind === 'openai') return {kind: 'openai'} as const;
  const baseUrl = form.baseUrl.trim().replace(/\/+$/, '');
  // Mirror the native validation before creating a credential field.
  if (!/^https:\/\/[a-zA-Z0-9.-]+(?::[0-9]{1,5})?(?:\/[a-zA-Z0-9._~-]+)*$/.test(baseUrl) ||
      baseUrl.length > 512 || /\/(?:\.{1,2})(?:\/|$)/.test(baseUrl) ||
      /\/(?:chat\/completions|responses|models|messages)$/i.test(baseUrl) ||
      /\/(?:sk-|apikey_|AIza)/i.test(baseUrl)) throw new Error('INVALID_BASE_URL');
  const model = form.model.trim();
  if (model && (!/^[a-zA-Z0-9][a-zA-Z0-9._/@:+-]{0,179}$/.test(model) || model.includes('..') ||
      model.includes('//') || model.endsWith('/') || /(?:sk-|apikey_|AIza)[a-z0-9_-]{10,}/i.test(model)))
    throw new Error('INVALID_MODEL_ID');
  return {kind: 'custom', baseUrl, protocol: form.protocol, ...(model ? {model} : {})} as const;
}

export function activeService({connection, services}: ConnectionSnapshot) {
  if (connection.mode !== 'magpie' && connection.codex !== 'magpie') return 'account';
  return services.find(s => s.activeModel && s.activeModel.startsWith(s.id + '/')) ?? 'advanced';
}

export function choicesFor(service: Service, connection: AssistantConnection, filter: string) {
  const prefix = service.id + '/', search = filter.trim().toLowerCase();
  return connection.models.filter(m => m.id.startsWith(prefix) && m.id.slice(prefix.length).toLowerCase().includes(search))
    .map(m => ({id: m.id, label: m.id.slice(prefix.length), active: m.id === service.activeModel}));
}
