import { normalize } from '../../main/frontend/src/desk/data';
import type { Frame } from '../../main/frontend/src/desk/types';

/** 按 dbserver 返回格式造一个 Frame。 */
export function frame(columns: string[], types: string[], dataset: unknown[][]): Frame {
    return normalize({ retCode: 0, data: { columnNames: columns, columnTypes: types, dataset } });
}

export const SALES = frame(['region', 'month', 'amount'], ['VARCHAR', 'INTEGER', 'INTEGER'], [
    ['East', 1, 10], ['East', 2, 20], ['North', 1, 5], ['North', 2, 7], ['East', 1, 1]
]);
