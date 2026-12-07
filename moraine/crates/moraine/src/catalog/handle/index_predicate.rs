//! Index selection for conjunctive SQL predicates.

use std::ops::Bound;

use super::{ReadOnlyCatalog, index_lookup::encode_range_bounds, index_probe_cache::Probe};
use crate::store::index_encoding::encode_ordered_values;

/// Maximum candidates worth collecting during query planning.
const MAX_PREDICATE_ROWS: usize = 4096;
use crate::{CatalogSnapshot, ColumnId, IndexInfo, IndexKeyValue, IndexState, Result, TableId};

/// A supported predicate on one stored column.
#[derive(Clone, Debug)]
pub struct IndexPredicate {
    /// Stable catalog column identifier.
    pub column: ColumnId,
    /// The comparison applied to that column.
    pub comparison: IndexComparison,
}

/// Comparisons an index can use to narrow a scan.
#[derive(Clone, Debug)]
pub enum IndexComparison {
    /// Equality to any listed value. NULL keys have already been removed.
    Any(Vec<IndexKeyValue>),
    /// SQL `IS NULL`.
    IsNull,
    /// A lower bound, inclusive when the boolean is true.
    Lower(IndexKeyValue, bool),
    /// An upper bound, inclusive when the boolean is true.
    Upper(IndexKeyValue, bool),
    /// Equality to a value every live row holds, derived from column
    /// statistics rather than asked by the statement. Extends a key like
    /// [`Self::Any`] but is never residual: an index that does not consume
    /// it still answers exactly.
    Implied(IndexKeyValue),
}

impl IndexComparison {
    fn is_implied(&self) -> bool {
        matches!(self, Self::Implied(_))
    }
}

/// Candidate rows returned by an automatically selected index.
pub struct IndexPredicateRows {
    /// Stable row identifiers; the caller retains residual predicates.
    pub rows: Vec<u64>,
    /// Every supplied predicate was answered exactly.
    pub exact: bool,
}

struct Plan {
    index: IndexInfo,
    prefixes: Vec<Vec<Option<IndexKeyValue>>>,
    /// Index columns the plan narrows by.
    used: usize,
    /// Predicates the statement asked that the plan consumed.
    asked: usize,
    lower: Option<(IndexKeyValue, bool)>,
    upper: Option<(IndexKeyValue, bool)>,
}

fn plan(index: IndexInfo, predicates: &[IndexPredicate]) -> Option<Plan> {
    let mut result = Plan {
        index,
        prefixes: vec![Vec::new()],
        used: 0,
        asked: 0,
        lower: None,
        upper: None,
    };
    for column in &result.index.columns {
        let comparisons: Vec<_> = predicates
            .iter()
            .filter(|p| p.column == *column)
            .map(|p| &p.comparison)
            .collect();
        // An asked equality wins over an implied one, which only fills in.
        let asked_values = comparisons.iter().find_map(|comparison| match comparison {
            IndexComparison::Any(values) => {
                Some(values.iter().cloned().map(Some).collect::<Vec<_>>())
            }
            IndexComparison::IsNull => Some(vec![None]),
            _ => None,
        });
        let values = asked_values.clone().or_else(|| {
            comparisons.iter().find_map(|comparison| match comparison {
                IndexComparison::Implied(value) => Some(vec![Some(value.clone())]),
                _ => None,
            })
        });
        if let Some(values) = values {
            // Bound expansion of independent IN lists across composite columns.
            if result.prefixes.len().saturating_mul(values.len()) > 4096 {
                break;
            }
            result.prefixes = result
                .prefixes
                .into_iter()
                .flat_map(|prefix| {
                    values.iter().map(move |value| {
                        let mut key = prefix.clone();
                        key.push(value.clone());
                        key
                    })
                })
                .collect();
            result.used += 1;
            result.asked += usize::from(asked_values.is_some());
            continue;
        }
        // A NULL prefix can still prune, but cannot serve an ordered range.
        if result
            .prefixes
            .iter()
            .any(|prefix| prefix.iter().any(Option::is_none))
        {
            break;
        }
        for comparison in comparisons {
            match comparison {
                IndexComparison::Lower(value, inclusive) if result.lower.is_none() => {
                    result.lower = Some((value.clone(), *inclusive));
                    result.used += 1;
                    result.asked += 1;
                }
                IndexComparison::Upper(value, inclusive) if result.upper.is_none() => {
                    result.upper = Some((value.clone(), *inclusive));
                    result.used += 1;
                    result.asked += 1;
                }
                _ => {}
            }
        }
        break;
    }
    // Unique indexes store NULL-bearing keys separately. An incomplete
    // non-null prefix cannot omit that region when trailing columns are free.
    let range_columns = usize::from(result.lower.is_some() || result.upper.is_some());
    if result.index.unique
        && result.prefixes.iter().any(|prefix| {
            prefix.iter().all(Option::is_some)
                && prefix.len() + range_columns < result.index.columns.len()
        })
    {
        return None;
    }
    (result.asked > 0).then_some(result)
}

fn range_bound(
    prefix: &[IndexKeyValue],
    edge: Option<&(IndexKeyValue, bool)>,
) -> Bound<Vec<IndexKeyValue>> {
    match edge {
        Some((value, inclusive)) => {
            let mut values = prefix.to_vec();
            values.push(value.clone());
            if *inclusive {
                Bound::Included(values)
            } else {
                Bound::Excluded(values)
            }
        }
        None if prefix.is_empty() => Bound::Unbounded,
        None => Bound::Included(prefix.to_vec()),
    }
}

impl ReadOnlyCatalog {
    /// Selects a ready index for a conjunction, returning candidates or `None`.
    /// Retain the original predicates unless `exact` is true.
    /// Call on a pinned read scope with that scope's snapshot. Probes that
    /// exceed 4,096 entries decline before row location.
    ///
    ///
    /// ```no_run
    /// # async fn example(catalog: &moraine::Catalog, table: moraine::TableId,
    /// # column: moraine::ColumnId) -> moraine::Result<()> {
    /// let scope = catalog.index_read_scope().await?;
    /// {
    ///     let snapshot = scope.reads().read_scope().await?;
    ///     let predicate = moraine::IndexPredicate {
    ///         column,
    ///         comparison: moraine::IndexComparison::IsNull,
    ///     };
    ///     let candidates = scope
    ///         .reads()
    ///         .index_predicate_rows(&snapshot, table, &[predicate])
    ///         .await?;
    /// }
    /// # Ok(()) }
    /// ```
    ///
    /// # Errors
    /// Returns lookup errors when a selected index cannot be read.
    #[doc(hidden)]
    pub async fn index_predicate_rows_projected(
        &self,
        snapshot: &CatalogSnapshot,
        table: TableId,
        predicates: &[IndexPredicate],
    ) -> Result<Option<IndexPredicateRows>> {
        let Some(plan) = snapshot
            .indexes_of(table)
            .into_iter()
            .filter(|index| index.state == IndexState::Ready && index.derived_only)
            .filter_map(|index| plan(index, predicates))
            .max_by_key(|plan| plan.used)
        else {
            return Ok(None);
        };
        let full_keys = plan.lower.is_none()
            && plan.upper.is_none()
            && plan.prefixes.iter().all(|prefix| {
                prefix.len() == plan.index.columns.len() && prefix.iter().all(Option::is_some)
            });
        let asked = predicates
            .iter()
            .filter(|predicate| !predicate.comparison.is_implied())
            .count();
        let exact = full_keys && plan.asked == asked;
        let probes = if full_keys {
            vec![Probe::Many(
                plan.prefixes
                    .iter()
                    .map(|prefix| {
                        encode_ordered_values(prefix, &plan.index.directions, &plan.index.nulls)
                    })
                    .collect::<Result<Vec<_>>>()?,
            )]
        } else {
            plan.prefixes
                .into_iter()
                .map(|prefix| {
                    if prefix.iter().any(Option::is_none) {
                        Ok(Probe::Nulls(
                            encode_ordered_values(
                                &prefix,
                                &plan.index.directions,
                                &plan.index.nulls,
                            )?,
                            false,
                        ))
                    } else {
                        let prefix = prefix.into_iter().flatten().collect::<Vec<_>>();
                        let (lower, upper) = encode_range_bounds(
                            &plan.index,
                            plan.index.id,
                            range_bound(&prefix, plan.lower.as_ref()),
                            range_bound(&prefix, plan.upper.as_ref()),
                        )?;
                        Ok(Probe::Range(lower, upper, false))
                    }
                })
                .collect::<Result<Vec<_>>>()?
        };
        let mut rows = Vec::new();
        for probe in probes {
            rows.extend(
                self.probe_limited(
                    table,
                    plan.index.id,
                    probe,
                    MAX_PREDICATE_ROWS + 1 - rows.len(),
                )
                .await?
                .iter()
                .copied(),
            );
            if rows.len() > MAX_PREDICATE_ROWS {
                return Ok(None);
            }
        }
        rows.sort_unstable();
        rows.dedup();
        Ok(Some(IndexPredicateRows { rows, exact }))
    }
}

impl ReadOnlyCatalog {
    /// Resolves a set of complete equality keys over `columns`, named in any
    /// order, through a ready index over those columns, filling any further
    /// index column from `implied`, the constants every live row holds.
    /// Every key is answered in full. Returns `None` when no such index exists
    /// or the set exceeds 4,096 keys or rows.
    ///
    /// # Errors
    /// Returns [`Error::Constraint`](crate::Error::Constraint) for a key that
    /// does not name every column, or a lookup error when the index cannot be
    /// read.
    #[doc(hidden)]
    pub async fn index_key_rows_projected(
        &self,
        snapshot: &CatalogSnapshot,
        table: TableId,
        columns: &[ColumnId],
        keys: &[Vec<IndexKeyValue>],
        implied: &[(ColumnId, IndexKeyValue)],
    ) -> Result<Option<Vec<u64>>> {
        if keys.len() > MAX_PREDICATE_ROWS || columns.is_empty() {
            return Ok(None);
        }
        let Some(index) = snapshot
            .indexes_of(table)
            .into_iter()
            .filter(|index| index.state == IndexState::Ready && index.derived_only)
            .find(|index| {
                columns.iter().all(|column| index.columns.contains(column))
                    && index.columns.iter().all(|column| {
                        columns.contains(column)
                            || implied.iter().any(|(implied, _)| implied == column)
                    })
            })
        else {
            return Ok(None);
        };
        let mut ordered = Vec::with_capacity(keys.len());
        for key in keys {
            if key.len() != columns.len() {
                return Err(crate::Error::Constraint(format!(
                    "index key set: a key of {} values does not name the {} columns",
                    key.len(),
                    columns.len()
                )));
            }
            let values = index
                .columns
                .iter()
                .map(
                    |column| match columns.iter().position(|named| named == column) {
                        Some(position) => key.get(position).cloned(),
                        None => implied
                            .iter()
                            .find(|(implied, _)| implied == column)
                            .map(|(_, value)| value.clone()),
                    },
                )
                .collect::<Option<Vec<_>>>()
                .ok_or_else(|| {
                    crate::Error::Constraint("index key set: columns repeat".to_owned())
                })?;
            ordered.push(encode_ordered_values(
                &values.into_iter().map(Some).collect::<Vec<_>>(),
                &index.directions,
                &index.nulls,
            )?);
        }
        let mut rows = self
            .probe_limited(
                table,
                index.id,
                Probe::Many(ordered),
                MAX_PREDICATE_ROWS + 1,
            )
            .await?
            .to_vec();
        if rows.len() > MAX_PREDICATE_ROWS {
            return Ok(None);
        }
        rows.sort_unstable();
        rows.dedup();
        Ok(Some(rows))
    }
}

#[cfg(test)]
mod tests;
