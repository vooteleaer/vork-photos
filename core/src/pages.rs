//! A list handed out in pages from one snapshot (ADR-0040 in vork-storage):
//! the Android app takes its photos 2000 at a time instead of as one string,
//! and a change between pages can't mix two versions of the list.

/// Items `offset .. offset + limit` of `all` (fewer at its end, none past it).
pub fn page<T: Clone>(all: &[T], offset: usize, limit: usize) -> Vec<T> {
    all.iter().skip(offset).take(limit).cloned().collect()
}

/// The list pages are taken from, until the next [`Snapshot::begin`].
#[derive(Default)]
pub struct Snapshot<T> {
    items: Vec<T>,
}

impl<T> Snapshot<T> {
    /// An empty one (for a `static`).
    pub const fn new() -> Self {
        Snapshot { items: Vec::new() }
    }
}

impl<T: Clone> Snapshot<T> {
    /// Takes `items` as the list; its length.
    pub fn begin(&mut self, items: Vec<T>) -> usize {
        self.items = items;
        self.items.len()
    }

    pub fn page(&self, offset: usize, limit: usize) -> Vec<T> {
        page(&self.items, offset, limit)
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
    fn pages_come_from_one_snapshot() {
        let mut snap = Snapshot::default();
        assert_eq!(snap.begin(vec![1, 2, 3]), 3);
        let first = snap.page(0, 2);
        let source = vec![9, 8]; // the library changed meanwhile
        let rest = snap.page(2, 2);
        assert_eq!([first, rest].concat(), vec![1, 2, 3]);
        snap.begin(source);
        assert_eq!(snap.page(0, 10), vec![9, 8]);
    }
}
