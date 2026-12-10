import assert from 'node:assert/strict';
import { test } from 'node:test';
import { NodeHtmlMarkdown } from '../src/plugins/modules/node-html-markdown/src/main.ts';

test('formatting respects delimiter options and omits ignored elements', () => {
  const html = '<p><b>First</b> and <i>last</i><script>hidden</script></p>';
  assert.equal(NodeHtmlMarkdown.translate(html, { emDelimiter: '*' }), '**First** and *last*');
});

test('inline code containing backticks gets a longer delimiter', () => {
  assert.equal(NodeHtmlMarkdown.translate('<code>a`b</code>'), '`` a`b ``');
});

test('fenced code keeps the language and literal Markdown characters', () => {
  const html = '<pre><code class="language-js">a * b</code></pre>';
  assert.equal(NodeHtmlMarkdown.translate(html), '```js\na * b\n```');
});

test('nested list indentation distinguishes children from ordered siblings', () => {
  const html = '<ol><li>A<ul><li>B</li></ul></li><li>C</li></ol>';
  assert.equal(NodeHtmlMarkdown.translate(html, { bulletMarker: '-' }), '1. A\n  - B\n2. C');
});

test('table conversion aligns columns and preserves a missing trailing cell', () => {
  const html = '<table><tr><th>Key</th><th>Item</th></tr><tr><td>A</td></tr></table>';
  assert.equal(NodeHtmlMarkdown.translate(html), '| Key | Item |\n| --- | ---- |\n| A   |      |');
});

test('empty table does not displace adjacent chapter text', () => {
  assert.equal(NodeHtmlMarkdown.translate('<p>Before</p><table></table><p>After</p>'), 'Before\n\nAfter');
});

test('links preserve destinations containing Markdown delimiters and distinguish bare labels', () => {
  const url = 'https://example.org/a_(b)*';
  const encoded = 'https://example.org/a%5F%28b%29%2A';
  assert.equal(NodeHtmlMarkdown.translate('<a>plain</a>'), 'plain');
  assert.equal(NodeHtmlMarkdown.translate(`<a href="${url}" title="chapter">Next</a>`), `[Next](${encoded} "chapter")`);
  assert.equal(NodeHtmlMarkdown.translate(`<a href="${url}">${url}</a>`, { useInlineLinks: true }), `<${encoded}>`);
});

test('embedded data images require opt-in; external image alt text and title survive', () => {
  const embedded = '<img alt="cover" src="data:image/png;base64,AA==">';
  assert.equal(NodeHtmlMarkdown.translate(embedded), '');
  assert.equal(NodeHtmlMarkdown.translate(embedded, { keepDataImages: true }), '![cover](data:image/png;base64,AA==)');
  assert.equal(NodeHtmlMarkdown.translate('<img alt="map" title="north" src="/map.png">'), '![map](/map.png "north")');
});
