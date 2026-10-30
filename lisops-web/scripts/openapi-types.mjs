// 标准 OpenAPI 工具入口：类型由 openapi-typescript 生成，Schema 交给 Ajv 校验。
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import openapiTS, { astToString } from 'openapi-typescript';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';
import ts from 'typescript';

if (process.argv[2] === '--validate') {
  const command = JSON.parse(readFileSync(0, 'utf8'));
  const ajv = new Ajv2020({ strict: false, strictNumbers: true });
  addFormats(ajv);
  const validate = ajv.compile({ ...command.schema, components: command.document.components });
  const valid = command.checkSchema ? true : validate(command.payload);
  process.stdout.write(JSON.stringify({ valid }));
} else {
  const aliases = [];
  const declarations = await openapiTS(pathToFileURL(process.argv[2]), {
    // TS 不支持组件索引属性的直接递归；仅把标准工具生成的 JSON 联合提为同义命名类型。
    postTransform(type, { path }) {
      if (path !== '#/components/schemas/JsonValue') return;
      const rewritten = ts.transform(type, [
        (context) => {
          const visit = (node) =>
            ts.isIndexedAccessTypeNode(node) &&
            ts.isLiteralTypeNode(node.indexType) &&
            ts.isStringLiteral(node.indexType.literal) &&
            node.indexType.literal.text === 'JsonValue'
              ? ts.factory.createTypeReferenceNode('JsonValue')
              : ts.visitEachChild(node, visit, context);
          return (node) => ts.visitNode(node, visit);
        }
      ]);
      aliases.push(
        ts.factory.createTypeAliasDeclaration(
          [ts.factory.createModifier(ts.SyntaxKind.ExportKeyword)],
          'JsonValue',
          undefined,
          rewritten.transformed[0]
        )
      );
      rewritten.dispose();
      return ts.factory.createTypeReferenceNode('JsonValue');
    }
  });
  process.stdout.write(astToString([...aliases, ...declarations]));
}
