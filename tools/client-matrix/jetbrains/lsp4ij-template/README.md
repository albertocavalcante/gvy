# GVY matrix language server

Import this folder into LSP4IJ 0.31.0 on IntelliJ IDEA 2025.3 or newer. Fill the three required inputs with the absolute
Java executable, private scratch server home, and the verified CI JAR. This starts a stdio server and asks gvy to deny
workspace-controlled build execution. The mapping covers the `.groovy` sources used by the shared scenarios. See the
adjacent parent `README.md` for the acceptance procedure.
