// Legado Tauri d9f1890 (MIT, see LICENSE-MIT.txt), adapted in Legado plus for Kindle and Android.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SplitResult {
    pub parts: Vec<String>,
    pub delimiter: Option<String>,
}

pub fn split_top_level(rule: &str, delimiters: &[&str]) -> SplitResult {
    let Some((_, delimiter)) = find_next_delimiter(rule, delimiters, 0) else {
        return SplitResult {
            parts: vec![rule.trim().to_string()],
            delimiter: None,
        };
    };

    let mut parts = Vec::new();
    let mut start = 0usize;
    let mut search_from = 0usize;
    while let Some((idx, _)) = find_next_delimiter(rule, &[delimiter], search_from) {
        parts.push(rule[start..idx].trim().to_string());
        start = idx + delimiter.len();
        search_from = start;
    }
    parts.push(rule[start..].trim().to_string());

    SplitResult {
        parts,
        delimiter: Some(delimiter.to_string()),
    }
}

pub(super) fn combine_list_parts<T>(rule: &str, select: impl FnMut(&str) -> Vec<T>) -> Vec<T> {
    combine_parts(rule, &["&&", "||", "%%"], select, true)
}

pub(super) fn combine_rule_parts<T>(
    rule: &str,
    operators: &[&str],
    select: impl FnMut(&str) -> Vec<T>,
) -> Vec<T> {
    combine_parts(rule, operators, select, false)
}

fn combine_parts<T>(
    rule: &str,
    operators: &[&str],
    mut select: impl FnMut(&str) -> Vec<T>,
    keep_empty_interleave_branches: bool,
) -> Vec<T> {
    let combo = split_top_level(rule, operators);
    // Android retains empty element groups but skips them when combining text.
    let keep_empty = keep_empty_interleave_branches && combo.delimiter.as_deref() == Some("%%");
    let mut groups = combo
        .parts
        .iter()
        .map(|part| select(part))
        .filter(|group| keep_empty || !group.is_empty());
    let Some(mut matches) = groups.next() else {
        return Vec::new();
    };

    match combo.delimiter.as_deref() {
        Some("&&") => matches.extend(groups.flatten()),
        Some("%%") => {
            // The first retained branch determines the row count.
            let mut remaining: Vec<_> = groups.map(Vec::into_iter).collect();
            let mut interleaved = Vec::new();
            for entry in matches {
                interleaved.push(entry);
                interleaved.extend(remaining.iter_mut().filter_map(Iterator::next));
            }
            matches = interleaved;
        }
        _ => {}
    }
    matches
}

pub(super) fn find_next_delimiter<'a>(
    rule: &'a str,
    delimiters: &[&'a str],
    from: usize,
) -> Option<(usize, &'a str)> {
    let mut square_depth = 0i32;
    let mut paren_depth = 0i32;
    let mut brace_depth = 0i32;
    let mut quote: Option<char> = None;
    let mut escaped = false;

    for (offset, ch) in rule.get(from..)?.char_indices() {
        let idx = from + offset;
        // A literal bracket in a script regex or a CSS selector must not
        // hide later rule delimiters. Honor escapes outside quotes too.
        if escaped {
            escaped = false;
            continue;
        }
        if let Some(active_quote) = quote {
            if ch == '\\' {
                escaped = true;
                continue;
            }
            if ch == active_quote {
                quote = None;
            }
            continue;
        }

        match ch {
            '"' | '\'' => {
                quote = Some(ch);
                continue;
            }
            '[' => square_depth += 1,
            ']' => square_depth -= 1,
            '(' => paren_depth += 1,
            ')' => paren_depth -= 1,
            '{' => brace_depth += 1,
            '}' => brace_depth -= 1,
            '\\' => {
                escaped = true;
                continue;
            }
            _ => {}
        }

        if square_depth == 0 && paren_depth == 0 && brace_depth == 0 {
            if let Some(delimiter) = delimiters.iter().find(|delimiter| {
                rule[idx..].starts_with(**delimiter)
                    && !(**delimiter == "@" && rule[idx..].starts_with("@@"))
            }) {
                return Some((idx, *delimiter));
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn split_ignores_delimiters_inside_attribute_selector() {
        let result = split_top_level(r#"div[a="x&&y"]&&span"#, &["&&", "||", "%%"]);

        assert_eq!(result.delimiter.as_deref(), Some("&&"));
        assert_eq!(result.parts, vec![r#"div[a="x&&y"]"#, "span"]);
    }
}
