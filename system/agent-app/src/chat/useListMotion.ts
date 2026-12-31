import {useEffect, useState} from 'react';
import {leavingMotion, listMove, rowMotions, type LiftedRow, type ListFrame, type ListGeometry, type ListRow, type RowMotion} from './listMotion';

/** A row that has just gone from its place, where that was, and how it goes. */
export type DepartedRow<Row> = {row: Row; top: number; motion: RowMotion};

const STILL: ReadonlyMap<string, RowMotion> = new Map();
/** Past this the rows are at rest: the longest a motion takes, and room for the frame it starts in. */
const SETTLED_MS = 1000;

type State<Row> = {
  rows: readonly Row[]; scope: string; change: number;
  motions: ReadonlyMap<string, RowMotion>; departed: readonly DepartedRow<Row>[];
};

const sameKeys = (a: readonly ListRow[], b: readonly ListRow[]) => a.length === b.length && a.every((row, index) => row.key === b[index].key);

/**
 * Animates the changes of a list's rows (see listMotion), whoever made them; the rows play it with
 * native/RowMotion. A change of [scope] is another list, not a change of this one, and shows at once.
 * A change on top of another starts from the places the rows were going to: what was still moving is
 * there at once.
 */
export function useListMotion<Row extends ListRow>({rows, scope, geometry, frame, motion, lifted}: {
  rows: readonly Row[]; scope: string; geometry: ListGeometry; frame: ListFrame;
  /** False under the system's reduced motion. */
  motion: boolean;
  /** The row whose card is up, null for none. */
  lifted: LiftedRow | null;
}): {motionOf: (key: string) => RowMotion | undefined; departed: readonly DepartedRow<Row>[]} {
  const [state, setState] = useState<State<Row>>({rows, scope, change: 0, motions: STILL, departed: []});
  let shown = state;
  if (rows !== state.rows || scope !== state.scope) {
    const change = state.change + 1;
    if (scope !== state.scope) shown = {rows, scope, change, motions: STILL, departed: []};
    else if (sameKeys(rows, state.rows)) shown = {...state, rows};
    else {
      const before = geometry.place(state.rows, frame), move = listMove(before, geometry.place(rows, frame), lifted?.key);
      shown = {rows, scope, change, motions: rowMotions(move, {change, moving: motion, lifted, unsettled: state.motions.keys()}),
        departed: state.rows.filter(row => move.leaving.includes(row.key) && row.key !== lifted?.key)
          .map(row => ({row, top: before.tops.get(row.key)!, motion: leavingMotion(change)}))};
    }
    setState(shown);
  }
  const {motions, departed} = shown;
  // A row that is drawn anew later (scrolled away and back) must not play an old change.
  useEffect(() => {
    if (!motions.size && !departed.length) return;
    const timer = setTimeout(() => setState(current => current.motions === motions ? {...current, motions: STILL, departed: []} : current), SETTLED_MS);
    return () => clearTimeout(timer);
  }, [motions, departed]);
  return {motionOf: key => motions.get(key), departed};
}
