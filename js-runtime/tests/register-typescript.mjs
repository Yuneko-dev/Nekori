import { readFileSync } from 'node:fs';
import { registerHooks } from 'node:module';
import { extname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const sourceRoots = [new URL('../src/', import.meta.url).href];
const isSource = url => sourceRoots.some(root => url?.startsWith(root));

registerHooks({
  resolve(specifier, context, nextResolve) {
    try {
      return nextResolve(specifier, context);
    } catch (error) {
      if (
        !['ERR_MODULE_NOT_FOUND', 'ERR_UNSUPPORTED_DIR_IMPORT'].includes(
          error.code,
        ) ||
        !isSource(context.parentURL) ||
        !specifier.startsWith('.') ||
        (extname(specifier) && !specifier.endsWith('.js'))
      )
        throw error;
      return nextResolve(
        specifier.endsWith('.js')
          ? specifier.slice(0, -3) + '.ts'
          : specifier + '.ts',
        context,
      );
    }
  },
  load(url, context, nextLoad) {
    if (!isSource(url) || !url.endsWith('.ts')) return nextLoad(url, context);
    const { outputText } = ts.transpileModule(
      readFileSync(new URL(url), 'utf8'),
      {
        fileName: fileURLToPath(url),
        compilerOptions: {
          module: ts.ModuleKind.ESNext,
          target: ts.ScriptTarget.ES2022,
          inlineSourceMap: true,
          inlineSources: true,
        },
      },
    );
    return { format: 'module', source: outputText, shortCircuit: true };
  },
});
