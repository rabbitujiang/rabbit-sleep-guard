import {readFile, rename, writeFile} from "node:fs/promises";
import {join} from "node:path";

const codes = new Set(["start","show","hide","create","bind","unbind","destroy","restart",
  "tick","switch","orb_on","orb_off","orb_error","end"]);
const between = (v,lo,hi) => Number.isSafeInteger(v) && v>=lo && v<=hi;
function validRow(row) {
  return Array.isArray(row) && row.length===6 && between(row[0],0,600000) &&
    codes.has(row[1]) && between(row[2],-1,1) && between(row[3],0,1) &&
    between(row[4],0,1) && between(row[5],-1,256);
}

// Keep one snapshot. Each upload contains the bounded history so a failed request can be skipped.
export async function saveProbe(store, body) {
  const {start,seq,done,rows} = body ?? {};
  if (!between(start,1,9999999999999) || !between(seq,1,1000000) || typeof done!=="boolean" ||
      !Array.isArray(rows) || rows.length!==Math.min(seq,96) || !rows.every(validRow) ||
      rows[0][1]!=="start") return false;
  const file=join(store.dataDir,"guard-probe.json");
  return store.withLock(async () => {
    let prev;
    try { prev=JSON.parse(await readFile(file,"utf8")); }
    catch (error) { if (error.code!=="ENOENT") throw error; }
    if (prev?.start===start && (seq<=prev.seq || prev.done)) return true;
    if (prev && start<prev.start && Date.now()-prev.received<600000) return false;
    await writeFile(file+".tmp",JSON.stringify({start,seq,done,rows,received:Date.now()}),{mode:0o600});
    await rename(file+".tmp",file);
    return true;
  });
}
