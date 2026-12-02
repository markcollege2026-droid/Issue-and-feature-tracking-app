# Room schema exports

Room writes generated schema JSON to this directory. Keep the directory in the checkout: Room's Android-test assets task validates its input before compiling on a clean runner. The database and its version-1-to-2 migration are defined and tested in app source; this directory does not replace them.
