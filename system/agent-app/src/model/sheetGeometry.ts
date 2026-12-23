export type ImeGeometry = {
  windowHeight: number;
  rootTop: number;
  rootHeight: number;
  imeBottom: number;
  visible: boolean;
};

const measured = (geometry: ImeGeometry | null): geometry is ImeGeometry => !!geometry
  && [geometry.windowHeight, geometry.rootTop, geometry.rootHeight, geometry.imeBottom].every(Number.isFinite)
  && geometry.windowHeight > 0 && geometry.rootHeight > 0;

/**
 * Where the keyboard starts, from the top of the root; null while nothing is covered. A position holds
 * whether or not Android has resized the root, so it can be compared with a height measured at another moment.
 */
export function keyboardTop(geometry: ImeGeometry | null): number | null {
  return measured(geometry) && geometry.visible && geometry.imeBottom > 0
    ? geometry.windowHeight - geometry.imeBottom - geometry.rootTop : null;
}

// All native coordinates belong to one Insets/layout observation. A root already resized
// by Android has zero overlap; an edge-to-edge root receives only the part still covered.
export function sheetSpace(geometry: ImeGeometry | null, fallbackHeight: number, topInset: number) {
  const height = measured(geometry) ? geometry.rootHeight : Math.max(1, fallbackHeight);
  const overlap = Math.max(0, Math.min(height, height - (keyboardTop(geometry) ?? height)));
  return {bottom: overlap, available: Math.max(1, height - overlap - Math.max(0, topInset))};
}
