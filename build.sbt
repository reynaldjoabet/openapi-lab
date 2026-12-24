import Dependencies.*

ThisBuild / scalaVersion := "3.10.1"
ThisBuild / version := "0.1.0-SNAPSHOT"
ThisBuild / version := "0.1.0-SNAPSHOT"

ThisBuild / scalacOptions := Seq(
  "-encoding",
  "UTF-8",
  "-no-indent",
  "-deprecation",
  "-feature",
  "-unchecked",
  // "-Werror",
  // "-Wunused:all",
  "-Wvalue-discard",
  "-Wnonunit-statement",
  "-language:strictEquality",
  "-Xcheck-macros",
  "-Xmax-inlines:64",
  "-coverage-out:coverage"
)

Global / onChangedBuildSource := ReloadOnSourceChanges

lazy val root = (project in file("."))
  .settings(
    name := "openapi-lab",
    libraryDependencies += munit % Test
  )
