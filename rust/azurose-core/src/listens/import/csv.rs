//! Minimal RFC-4180 reader plus the header-driven CSV dispatch.

use super::{ImportError, ParsedFile, apple, lastfm};

pub(super) struct Table {
    /// Lower-cased, trimmed header names (empty when the file has no header row).
    pub headers: Vec<String>,
    pub rows: Vec<Vec<String>>,
}

impl Table {
    /// Index of the first header matching one of `names` (earlier names win).
    pub fn col(&self, names: &[&str]) -> Option<usize> {
        names
            .iter()
            .find_map(|n| self.headers.iter().position(|h| h == n))
    }
}

/// Cell text, trimmed; empty when the column or cell is missing.
pub(super) fn cell(row: &[String], i: Option<usize>) -> &str {
    i.and_then(|i| row.get(i)).map_or("", |s| s.trim())
}

/// Picks `,`, `;` or tab from the first line (commas outside quotes win).
fn detect_delimiter(text: &str) -> char {
    let (mut comma, mut semi, mut tab, mut quoted) = (0, 0, 0, false);
    for c in text.chars() {
        match c {
            '"' => quoted = !quoted,
            '\n' | '\r' if !quoted => break,
            ',' if !quoted => comma += 1,
            ';' if !quoted => semi += 1,
            '\t' if !quoted => tab += 1,
            _ => {}
        }
    }
    if comma > 0 || (semi == 0 && tab == 0) {
        ','
    } else if semi >= tab {
        ';'
    } else {
        '\t'
    }
}

pub(super) fn parse_rows(text: &str, delim: char) -> Vec<Vec<String>> {
    let mut rows = Vec::new();
    let mut row: Vec<String> = Vec::new();
    let mut field = String::new();
    let mut in_quotes = false;
    let mut chars = text.chars().peekable();
    let mut end_row = |row: &mut Vec<String>, field: &mut String| {
        row.push(std::mem::take(field));
        let r = std::mem::take(row);
        if !(r.len() == 1 && r[0].trim().is_empty()) {
            rows.push(r);
        }
    };
    while let Some(c) = chars.next() {
        if in_quotes {
            if c == '"' {
                if chars.peek() == Some(&'"') {
                    chars.next();
                    field.push('"');
                } else {
                    in_quotes = false;
                }
            } else {
                field.push(c);
            }
            continue;
        }
        match c {
            '"' if field.is_empty() => in_quotes = true,
            c if c == delim => row.push(std::mem::take(&mut field)),
            '\r' | '\n' => {
                if c == '\r' && chars.peek() == Some(&'\n') {
                    chars.next();
                }
                end_row(&mut row, &mut field);
            }
            c => field.push(c),
        }
    }
    if !field.is_empty() || !row.is_empty() {
        end_row(&mut row, &mut field);
    }
    rows
}

pub(super) fn parse_csv_file(text: &str) -> Result<ParsedFile, ImportError> {
    let text = text.strip_prefix('\u{feff}').unwrap_or(text);
    let mut rows = parse_rows(text, detect_delimiter(text));
    if rows.is_empty() {
        return Err(ImportError::Unrecognized);
    }
    let headers: Vec<String> = rows[0].iter().map(|h| h.trim().to_lowercase()).collect();
    let table = Table {
        headers,
        rows: rows.split_off(1),
    };
    if let Some(r) = apple::parse_daily(&table) {
        return Ok(r);
    }
    if let Some(r) = apple::parse_activity(&table) {
        return Ok(r);
    }
    if let Some(r) = lastfm::parse_headered(&table) {
        return Ok(r);
    }
    // Headerless Last.fm export: the "header" is really the first record.
    let mut all = rows;
    all.extend(table.rows);
    lastfm::parse_headerless(&all).ok_or(ImportError::Unrecognized)
}
