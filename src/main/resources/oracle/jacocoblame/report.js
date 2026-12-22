/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */
'use strict';

document.querySelectorAll('table[data-default-sort-column]').forEach(table => {
    const headers = Array.from(table.querySelectorAll('th'));
    const body = table.tBodies[0];
    let column = Number(table.dataset.defaultSortColumn);
    let direction = table.dataset.defaultSortDirection;

    function sort() {
        const rows = Array.from(body.rows);
        rows.sort((left, right) => {
            const a = left.cells[column];
            const b = right.cells[column];
            const comparison = a.hasAttribute('data-sort-number')
                ? Number(a.dataset.sortNumber) - Number(b.dataset.sortNumber)
                : a.textContent.localeCompare(b.textContent, undefined, { sensitivity: 'base' });
            return direction === 'asc' ? comparison : -comparison;
        });
        rows.forEach(row => body.appendChild(row));
        headers.forEach((header, index) => header.setAttribute('aria-sort', index === column
            ? (direction === 'asc' ? 'ascending' : 'descending') : 'none'));
    }

    headers.forEach((header, index) => {
        header.querySelector('button').addEventListener('click', () => {
            direction = column === index && direction === 'asc' ? 'desc' : 'asc';
            column = index;
            sort();
        });
    });
    sort();
});
