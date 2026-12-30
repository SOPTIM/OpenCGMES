@rem    Copyright (c) 2026 SOPTIM AG
@rem    SPDX-License-Identifier: Apache-2.0
@rem
@rem Shared launcher. The distribution installs a copy under each command name.
@rem Override the default maximum heap with JAVA_OPTS, e.g. set JAVA_OPTS=-Xmx8g
@rem For cimxml2jsonld only, CIMXML2JSONLD_OPTS follows JAVA_OPTS.
@rem Uses %JAVA_HOME%\bin\java.exe if JAVA_HOME is set, otherwise java from the PATH.
@echo off
setlocal
set "HOME_DIR=%~dp0.."
if defined JAVA_HOME (
  set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
) else (
  set "JAVA_EXE=java"
)
set "COMMAND="
if /i "%~n0"=="cimxml2diff" set "COMMAND=cimxml2diff"
if /i "%~n0"=="cimxml2full" set "COMMAND=cimxml2full"
if defined COMMAND set "CIMXML2JSONLD_OPTS="
@rem Later options win: the defaults come first, user options last
"%JAVA_EXE%" -Xmx@default.heap@ %JAVA_OPTS% %CIMXML2JSONLD_OPTS% -jar "%HOME_DIR%\lib\cimxml-cli-${project.version}.jar" %COMMAND% %*
exit /b %ERRORLEVEL%
