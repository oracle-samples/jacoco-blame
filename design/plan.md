Generate a library in java that can produce a jacoco coverage report of line coverage,
by the user who last added/modified each line in git.

It should contain a Main class that takes the following input:
1) a jacoco.xml file.
2) location of the git repo (locally on disk)

Output should be in an html file.

However it should also be modular so if I want to add a maven extension or ant extension, I can call the java library directly.

Do not rely on any thirdpary java libraries.


It's ok to assume that the script can call 'git'

It should contain a "Coverage by Author" table with columns: Author, Covered, Missed, Total, Coverage, Files.
Each column should be clickable, to sort the whole table by that column (ascending or descending).
The default sort should be by the Missed column, descending.

Under the title "Coverage by Author", note "based on `git blame` (user who last edited each line)"

The "Resolved Files" and "Unresolved Coverage" sections should be:
-collapsed by default
-sortable by each column (ascending or descending)

Each section should include a horizontal scrollbar, if the content is too wide to fit.



In the generated code for this java library, every source file should be prefaced a comment:  
Copyright (c) 2026 Oracle and/or its affiliates.
Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
