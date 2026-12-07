import type { ReaderHost, Unsubscribe } from '../protocol/reader-api.ts';

interface Labels { hasNext: boolean; finishedText: string; nextText: string; noNextText: string }

export function registerNextChapterCommand(host: ReaderHost, mount: HTMLElement): Unsubscribe {
  let labels: Labels | null = null;
  let container: HTMLDivElement | null = null;
  const render = (): void => {
    container?.remove();
    container = null;
    if (!labels) return;
    const document = mount.ownerDocument;
    container = document.createElement('div');
    container.id = 'nekori-next-chapter';
    const finished = van.tags.div({ class: 'info-text' }, labels.finishedText);
    container.append(finished);
    if (labels.hasNext) {
      const button = van.tags.button({ class: 'next-button', type: 'button' }, labels.nextText);
      button.addEventListener('click', (event) => {
        event.stopPropagation();
        host.emit('navigation.openNext', {});
      });
      container.append(button);
    } else {
      const message = van.tags.div({ class: 'info-text' }, labels.noNextText);
      container.append(message);
    }
    mount.append(container);
  };
  const unsubscribe = host.onCommand('ui.configureNextChapter', (value) => {
    if (!isRecord(value) || typeof value.hasNext !== 'boolean' || typeof value.finishedText !== 'string' || typeof value.nextText !== 'string' ||
        typeof value.noNextText !== 'string') throw new TypeError('Invalid next chapter labels');
    labels = { hasNext: value.hasNext, finishedText: value.finishedText, nextText: value.nextText, noNextText: value.noNextText };
    render();
  });
  return () => {
    unsubscribe();
    container?.remove();
    container = null;
  };
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}
import van from 'vanjs-core';
