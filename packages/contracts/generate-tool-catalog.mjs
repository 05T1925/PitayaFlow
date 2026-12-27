import {writeFileSync} from 'node:fs'
import {generateToolCatalog, serializeToolCatalog} from './tool-catalog-snapshot.mjs'

writeFileSync(new URL('./tool-catalog-snapshot.json', import.meta.url), serializeToolCatalog(generateToolCatalog()))
process.stdout.write('tool catalog snapshot written: packages/contracts/tool-catalog-snapshot.json\n')
