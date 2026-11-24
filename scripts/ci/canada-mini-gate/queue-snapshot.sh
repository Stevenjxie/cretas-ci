#!/bin/bash
# Shared by the hosted router and macOS Bash 3.2 refill.
# Validate every page, including the API totals (list-runs filters can cap results).

# Result and budget belong to the caller. Each gh invocation reads exactly one page.
mini_queue_pages() {
  local endpoint="$1" filter="$2" page=1 page_count=1 records header total extra
  pages=
  while [ "$page" -le "$page_count" ]; do
    [ "$requests_left" -gt 0 ] || return 1
    requests_left=$((requests_left - 1))
    records=$("${GH:-gh}" api "$endpoint&per_page=100&page=$page" -q "$filter") || return 1
    records=${records//$'\r'/}
    if [ "$page" -eq 1 ]; then
      read -r header total extra <<< "$records"
      [ "$header" = total ] && [ -z "$extra" ] || return 1
      [[ "$total" =~ ^(0|[1-9][0-9]{0,8})$ ]] || return 1
      page_count=$(( (total + 99) / 100 ))
      if [ "$((page_count - 1))" -gt "$requests_left" ]; then
        echo "mini queue snapshot exceeds REST page budget" >&2
        return 2
      fi
      pages="$records"
    else
      pages="$pages"$'\n'"$records"
    fi
    page=$((page + 1))
  done
}

mini_queue_cursor_valid() {
  [[ "$1" =~ ^(0|[1-9][0-9]{0,17})$ ]]
}

mini_queue_snapshot() {
  local repo="$1" exclude="$2" workflows="$3" labels="$4"
  # Hosted needs an exact total. Refill can act on a lower bound of proven
  # queued jobs and rotates through the remaining runs on later polls.
  local cursor="${5:-}" next_cursor=0 later_ids= earlier_ids= rc
  if [ "${5+x}" = x ]; then mini_queue_cursor_valid "$cursor" || return 1; fi
  local status pages ids all_ids= id counts queued=0 busy=0
  # Shared cache at one refresh per 20 s: 180 × 16 = 2,880 REST reads/hour.
  local active_limit=12 requests_left=16
  local run_filter job_filter workflow_prefix= run_source='.path | split("/") | last'
  local label_match='any($labels[]; . as $tag | $mini | index($tag) != null)'
  if [ -n "$cursor" ]; then
    workflow_prefix=.github/workflows/
    run_source='(.path | strings | select(test("^[^[:space:]]+$"))) // "-"'
    label_match='($mini | map(ascii_downcase)) as $slot
      | if ($labels | type) != "array" then false
        else ($labels | length) > 0
          and all($labels[]; if type == "string" then ascii_downcase as $tag | $slot | index($tag) != null else false end)
        end'
  fi
  run_filter='("total " + (.total_count | tostring)), (.workflow_runs[] | [.id, ('"$run_source"')] | join(" "))'
  case "$labels" in ''|*[!a-zA-Z0-9_\ -]*) return 1 ;; esac
  job_filter='("total " + (.total_count | tostring)), (.jobs[] |'
  job_filter="$job_filter (\"$labels\" | split(\" \")) as \$mini | "'(.labels // []) as $labels
    | [.id, .status, ('"$label_match"')] | map(tostring) | join(" "))'

  for status in queued in_progress; do
    mini_queue_pages "repos/$repo/actions/runs?status=$status" "$run_filter" || return 1
    ids=$(awk -v workflows="$workflows" -v prefix="$workflow_prefix" '
      BEGIN { n = split(workflows, names, " "); for (i = 1; i <= n; i++) allowed[prefix names[i]] = 1 }
      $1 == "total" && NF == 2 && $2 ~ /^[0-9]+$/ {
        if (headers++ && total != $2) bad = 1
        total = $2; next
      }
      NF == 2 && $1 ~ /^[1-9][0-9]*$/ && length($1) <= 18 {
        if (seen[$1]++) bad = 1
        count++; if ($2 in allowed) print $1; next
      }
      { bad = 1 }
      END { if (bad || !headers || total >= 1000 || count + 0 != total) exit 1 }
    ' <<< "$pages") || return 1
    all_ids="$all_ids $ids"
  done

  local seen=' ' active_ids= active_count=0
  for id in $all_ids; do
    [ "$id" = "$exclude" ] && continue
    case "$seen" in *" $id "*) continue ;; esac
    seen="$seen$id "
    active_count=$((active_count + 1))
    active_ids="$active_ids $id"
  done
  if [ -z "$cursor" ] && [ "$active_count" -gt "$active_limit" ]; then
    echo "mini queue snapshot has $active_count active runs (limit $active_limit)" >&2
    return 1
  fi
  if [ "$active_count" -gt 0 ] && [ "$requests_left" -eq 0 ]; then
    echo "mini queue snapshot has no REST pages left for jobs" >&2
    return 1
  fi
  if [ -n "$cursor" ]; then
    ids=$(printf '%s\n' $active_ids | sort -n) || return 1
    for id in $ids; do
      if [ "$id" -gt "$cursor" ]; then later_ids="$later_ids $id"
      else earlier_ids="$earlier_ids $id"; fi
    done
    active_ids="$later_ids $earlier_ids"
  fi
  for id in $active_ids; do
    # One complete jobs list can prove work is ready. Stop before opening
    # another endpoint so later reads cannot block already assigned work.
    if [ -n "$cursor" ] && { [ "$queued" -gt 0 ] || [ "$requests_left" -eq 0 ]; }; then
      printf '%s %s %s\n' "$queued" "$busy" "$next_cursor"
      return 0
    fi
    if mini_queue_pages "repos/$repo/actions/runs/$id/jobs?filter=latest" "$job_filter"; then
      :
    else
      rc=$?
      if [ -n "$cursor" ]; then
        # Retry a deferred endpoint with a fresh budget. Move on after an
        # actual failed read or an endpoint that could not fit an empty scan.
        if [ "$rc" -ne 2 ] || [ "$next_cursor" -eq 0 ]; then next_cursor="$id"; fi
        printf 'unavailable 0 %s\n' "$next_cursor"
      fi
      return 1
    fi
    counts=$(awk '
      $1 == "total" && NF == 2 && $2 ~ /^[0-9]+$/ {
        if (headers++ && total != $2) bad = 1
        total = $2; next
      }
      NF == 3 && $1 ~ /^[1-9][0-9]*$/ && $2 ~ /^[a-z_]+$/ && $3 ~ /^(true|false)$/ {
        if (seen[$1]++) bad = 1
        count++
        if ($3 == "true") {
          if ($2 == "queued") queued++
          if ($2 == "in_progress") busy++
        }
        next
      }
      { bad = 1 }
      END { if (bad || !headers || count + 0 != total) exit 1; print queued + 0, busy + 0 }
    ' <<< "$pages") || {
      if [ -n "$cursor" ]; then printf 'unavailable 0 %s\n' "$id"; fi
      return 1
    }
    queued=$((queued + ${counts% *}))
    busy=$((busy + ${counts#* }))
    next_cursor="$id"
  done
  if [ -n "$cursor" ]; then printf '%s %s 0\n' "$queued" "$busy"
  else printf '%s %s\n' "$queued" "$busy"; fi
}
