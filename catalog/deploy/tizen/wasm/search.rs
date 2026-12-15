// The host owns the linear memory layout (see search.js). Titles and queries
// are normalized UTF-8. A zero byte terminates each title and never occurs in it.
#![no_std]
use core::{panic::PanicInfo, slice};

#[panic_handler]
fn panic(_: &PanicInfo) -> ! {
    core::arch::wasm32::unreachable()
}

// A conservative trigram filter. Hash collisions cost a substring check.
// Reset at spaces so reordering query words never rejects a valid match.
fn signature(text: &[u8]) -> u32 {
    let mut mask = 0;
    for word in text.split(|&b| b == b' ') {
        for gram in word.windows(3) {
            let hash = u32::from(gram[0]) * 961 + u32::from(gram[1]) * 31 + u32::from(gram[2]);
            mask |= 1 << (hash.wrapping_mul(2654435761) >> 27);
        }
    }
    mask
}

#[no_mangle]
pub unsafe extern "C" fn append(bytes: *const u8, size: usize, offsets: *mut u32, masks: *mut u32) {
    let text = slice::from_raw_parts(bytes, size);
    let mut start = 0;
    let mut row = 0;
    for (i, &byte) in text.iter().enumerate() {
        if byte != 0 {
            continue;
        }
        *offsets.add(row) = bytes.add(start) as u32;
        *masks.add(row) = signature(&text[start..i]);
        row += 1;
        start = i + 1;
    }
    *offsets.add(row) = bytes.add(size) as u32;
}

fn contains(title: &[u8], needle: &[u8]) -> bool {
    // Most positions differ in the first byte. Avoid a variable-length memory
    // comparison there (especially for common one- and two-letter queries).
    if needle.len() == 1 {
        return title.contains(&needle[0]);
    }
    title
        .windows(needle.len())
        .any(|part| part[0] == needle[0] && part[1..] == needle[1..])
}

#[no_mangle]
pub unsafe extern "C" fn search(
    count: usize,
    offsets: *const u32,
    masks: *const u32,
    query: *const u8,
    size: usize,
    ranks: *mut u8,
    output: *mut u32,
) -> usize {
    let needle = slice::from_raw_parts(query, size);
    if needle.is_empty() {
        return 0;
    }
    let mask = signature(needle);
    let multi = needle.contains(&b' ');
    let mut counts = [0; 4];
    for i in 0..count {
        let mut rank = 4;
        if *masks.add(i) & mask == mask {
            let start = *offsets.add(i);
            let len = *offsets.add(i + 1) - start - 1;
            let title = slice::from_raw_parts(start as *const u8, len as usize);
            rank = if title == needle {
                0
            } else if title.starts_with(needle) {
                1
            } else if contains(title, needle) {
                2
            } else if multi
                && needle
                    .split(|&b| b == b' ')
                    .all(|word| contains(title, word))
            {
                3
            } else {
                4
            };
        }
        *ranks.add(i) = rank as u8;
        if rank < 4 {
            counts[rank] += 1;
        }
    }
    let mut positions = [
        0,
        counts[0],
        counts[0] + counts[1],
        counts[0] + counts[1] + counts[2],
    ];
    for i in 0..count {
        let rank = *ranks.add(i) as usize;
        if rank < 4 {
            *output.add(positions[rank]) = i as u32;
            positions[rank] += 1;
        }
    }
    positions[3]
}
