//! Lists handed out in pages (ADR-0040 in vork-storage): the Android app
//! takes its photos 2000 at a time instead of as one string. Each load gets
//! a list of its own, so loads that overlap don't mix their pages, and a
//! change between pages can't mix two versions of a list.

use std::collections::HashMap;

/// Items `offset .. offset + limit` of `all` (fewer at its end, none past it).
pub fn page<T: Clone>(all: &[T], offset: usize, limit: usize) -> Vec<T> {
    all.iter().skip(offset).take(limit).cloned().collect()
}

/// The lists being handed out, by the ID [`Snapshots::begin`] gave.
pub struct Snapshots<T> {
    lists: Option<HashMap<u64, Vec<T>>>,
    next: u64,
}

impl<T> Default for Snapshots<T> {
    fn default() -> Self {
        Self::new()
    }
}

impl<T> Snapshots<T> {
    /// None yet (for a `static`).
    pub const fn new() -> Self {
        Snapshots { lists: None, next: 1 }
    }

    /// Keeps `items` as a list of its own: its ID and length.
    pub fn begin(&mut self, items: Vec<T>) -> (u64, usize) {
        let id = self.next;
        self.next += 1;
        let n = items.len();
        self.lists.get_or_insert_with(HashMap::new).insert(id, items);
        (id, n)
    }

    /// Lets list `id` go.
    pub fn end(&mut self, id: u64) {
        if let Some(l) = self.lists.as_mut() {
            l.remove(&id);
        }
    }
}

impl<T: Clone> Snapshots<T> {
    /// A page of list `id`; none if there's no such list (ended).
    pub fn page(&self, id: u64, offset: usize, limit: usize) -> Option<Vec<T>> {
        self.lists.as_ref()?.get(&id).map(|all| page(all, offset, limit))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pages_cover_the_list_once() {
        let all = vec![1, 2, 3, 4, 5];
        assert_eq!(page(&all, 0, 2), vec![1, 2]);
        assert_eq!(page(&all, 2, 2), vec![3, 4]);
        assert_eq!(page(&all, 4, 2), vec![5]);
        assert_eq!(page(&all, 6, 2), Vec::<i32>::new());
    }

    #[test]
    fn overlapping_loads_keep_their_own_lists() {
        let mut snaps = Snapshots::default();
        let (a, n) = snaps.begin(vec![1, 2, 3]);
        assert_eq!(n, 3);
        let first = snaps.page(a, 0, 2).unwrap();
        // Another load starts before the first is through.
        let (b, _) = snaps.begin(vec![9, 8]);
        assert_eq!([first, snaps.page(a, 2, 2).unwrap()].concat(), vec![1, 2, 3]);
        assert_eq!(snaps.page(b, 0, 10).unwrap(), vec![9, 8]);
        // Ended: let go, and asked for no more.
        snaps.end(a);
        assert_eq!(snaps.page(a, 0, 2), None);
        assert_eq!(snaps.page(b, 0, 1).unwrap(), vec![9]);
    }
}
