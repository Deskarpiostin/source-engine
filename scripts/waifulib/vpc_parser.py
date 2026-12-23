# encoding: utf-8
from __future__ import print_function
import os
import re

SOURCE_EXTS = ('.c', '.cc', '.cpp', '.cxx')

TOKEN = re.compile(r'''
	  (?P<comment>//[^\n]*|/\*.*?\*/)
	| (?P<cont>\\[ \t\r]*(?://[^\n]*)?\n)
	| (?P<nl>\n)
	| (?P<space>[ \t\r]+)
	| (?P<str>"[^"\n]*")
	| (?P<cond>\[[^\]\n]*\])
	| (?P<brace>[{}])
	| (?P<word>(?:\$\([^)\n]*\)|[^ \t\r\n"{}\[])+)
	| (?P<bad>.)
''', re.VERBOSE | re.DOTALL)

class VPCError(Exception):
	pass

def read_tree(path):
	with open(path, 'rb') as f:
		text = f.read().decode('utf-8-sig', 'replace')

	root = []
	stack = [root]
	words, conds = [], []
	lineno = [1, 1] # current, start of statement

	def flush():
		if words or conds:
			stack[-1].append([list(words), list(conds), None, lineno[1]])
			del words[:], conds[:]

	for m in TOKEN.finditer(text):
		kind, value = m.lastgroup, m.group()
		if kind in ('str', 'word', 'cond'):
			if not words and not conds:
				lineno[1] = lineno[0]
			if kind == 'cond':
				conds.append(value[1:-1])
			else:
				words.append(value[1:-1] if kind == 'str' else value)
		elif kind == 'nl':
			flush()
		elif kind == 'brace':
			flush()
			if value == '{':
				if not stack[-1]:
					raise VPCError('%s:%d: block without a header' % (path, lineno[0]))
				children = []
				stack[-1][-1][2] = children
				stack.append(children)
			else:
				if len(stack) == 1:
					raise VPCError('%s:%d: unmatched }' % (path, lineno[0]))
				stack.pop()
		elif kind == 'bad':
			raise VPCError('%s:%d: unexpected %r' % (path, lineno[0], value))
		lineno[0] += value.count('\n')
	flush()

	if len(stack) != 1:
		raise VPCError('%s: missing }' % path)
	return root

def evaluate(expr, lookup):
	tokens = re.findall(r'&&|\|\||!|\(|\)|[A-Za-z0-9_]+', expr)
	pos = [0]

	def peek():
		return tokens[pos[0]] if pos[0] < len(tokens) else None

	def take():
		tok = peek()
		if tok is None:
			raise VPCError('bad condition [%s]' % expr)
		pos[0] += 1
		return tok

	def atom():
		tok = take()
		if tok == '!':
			return not atom()
		if tok == '(':
			value = either()
			take()
			return value
		return lookup(tok)

	def both():
		value = atom()
		while peek() == '&&':
			take()
			value = atom() and value
		return value

	def either():
		value = both()
		while peek() == '||':
			take()
			value = both() or value
		return value

	return either()

_dir_cache = {}

def fix_case(path):
	path = os.path.normpath(path.replace('\\', '/'))
	if os.path.exists(path):
		return path
	result = '/' if path.startswith('/') else ''
	for part in path.split('/'):
		if not part:
			continue
		candidate = os.path.join(result, part)
		if part not in ('.', '..') and not os.path.exists(candidate):
			directory = result or '.'
			if directory not in _dir_cache:
				_dir_cache[directory] = os.listdir(directory) if os.path.isdir(directory) else []
			for name in _dir_cache[directory]:
				if name.lower() == part.lower():
					candidate = os.path.join(result, name)
					break
		result = candidate
	return result

class Project(object):
	def __init__(self, conditionals, macros, configuration, follow_includes):
		self.conditionals = dict((k.upper(), v) for k, v in conditionals.items())
		self.forced = set(self.conditionals)
		self.macros = dict((k.upper(), v) for k, v in macros.items())
		self.configuration = configuration.lower()
		self.follow_includes = follow_includes
		self.settings = {'$preprocessordefinitions': [], '$additionalincludedirectories': []}
		self.files = {}     # lowercase path to path in insertion order via self.order
		self.order = []
		self.generated = []
		self.libs = []
		self.warnings = []

	def enabled(self, conds):
		def lookup(name):
			value = self.conditionals.get(name.upper())
			return value is not None and value != '0'
		return all(evaluate(c, lookup) for c in conds)

	def expand(self, text):
		if '$' not in text:
			return text
		for name in sorted(self.macros, key=len, reverse=True):
			value = self.macros[name]
			text = re.sub(r'(?i)\$' + re.escape(name), lambda m: value, text)
		return text

	def load(self, path):
		self.run(read_tree(path), path)

	def run(self, statements, script):
		for words, conds, children, line in statements:
			if not self.enabled(conds):
				continue
			if not words: # anonymous block
				continue
			key = words[0].lower()
			args = words[1:]
			if key == '$macro' or key.startswith('$macrorequired'):
				name = args[0].lstrip('$').upper()
				if key == '$macro' or name not in self.macros:
					# legacy mode skips the include that would have defined it
					if key == '$macrorequired' and len(args) < 2 and self.follow_includes:
						raise VPCError('%s:%d: macro %s must be defined' % (script, line, name))
					self.macros[name] = self.expand(' '.join(args[1:]))
			elif key == '$conditional':
				name = args[0].lstrip('$').upper()
				if name not in self.forced: # -D wins
					self.conditionals[name] = self.expand(args[1]) if len(args) > 1 else '1'
			elif key == '$include':
				if self.follow_includes:
					path = fix_case(self.expand(args[0]))
					if os.path.isfile(path):
						self.load(path)
					else:
						self.warnings.append('%s:%d: missing include %s' % (script, line, path))
			elif key == '$configuration':
				if not args or args[0].lower() == self.configuration:
					self.configure(children or [])
			elif key in ('$project', '$folder'):
				self.run(children or [], script)
			elif key in ('$file', '-$file', '$dynamicfile'):
				self.file(key, args, children)
			elif key in ('$lib', '$implib', '$libexternal', '$implibexternal'):
				for name in args:
					name = self.expand(name).replace('\\', '/')
					if name not in self.libs:
						self.libs.append(name)

	def configure(self, statements):
		for words, conds, children, line in statements:
			if not self.enabled(conds) or not words:
				continue
			if words[0].lower() != '$compiler':
				continue
			for prop, pconds, _, _ in children or []:
				if not prop or not self.enabled(pconds) or prop[0].lower() not in self.settings:
					continue
				key = prop[0].lower()
				old, new = self.settings[key], []
				for item in re.split(r'[;,]', ';'.join(prop[1:])):
					item = item.strip()
					if item.upper() == '$BASE':
						new += old
					elif item:
						new.append(self.expand(item))
				self.settings[key] = [x for i, x in enumerate(new) if x not in new[:i]]

	def excluded(self, statements):
		result = False
		for words, conds, children, _ in statements or []:
			if not self.enabled(conds) or not words:
				continue
			key = words[0].lower()
			if key == '$excludedfrombuild':
				result = words[1].lower() in ('yes', 'true', '1')
			elif key == '$compiler' or (key == '$configuration' and
					(len(words) == 1 or words[1].lower() == self.configuration)):
				result = self.excluded(children) or result
		return result

	def file(self, key, names, config):
		excluded = self.excluded(config)
		for name in names:
			path = fix_case(self.expand(name))
			low = path.lower()
			if key == '$dynamicfile':
				if not excluded and path not in self.generated:
					self.generated.append(path)
			elif key == '-$file' or excluded:
				if self.files.pop(low, None) is not None:
					self.order.remove(low)
			elif low not in self.files:
				self.files[low] = path
				self.order.append(low)

	def result(self):
		paths = [self.files[k] for k in self.order]
		includes = []
		for inc in self.settings['$additionalincludedirectories']:
			inc = fix_case(inc)
			# host headers break cross builds
			if not inc.startswith('/usr/') and inc not in includes:
				includes.append(inc)
		return {
			'defines': list(self.settings['$preprocessordefinitions']),
			'includes': includes,
			'sources': [p for p in paths if p.lower().endswith(SOURCE_EXTS)],
			'protos': [p for p in paths if p.lower().endswith('.proto')],
			'generated': self.generated,
			'libs': self.libs,
			'warnings': self.warnings,
		}

def platform_setup(defines, sdk):
	conditionals = {}
	for define in defines:
		name, _, value = define.partition('=')
		conditionals[name] = value or '1'

	macros = {}
	if not sdk:
		return conditionals, macros

	names = set(conditionals)
	bits = '64' if 'PLATFORM_64BITS' in names else '32'
	ext = '.so'
	if names & set(['WIN32', '_WIN32']):
		ext = '.dll'
		conditionals.pop('WIN32', None)
		conditionals.update({'WINDOWS': '1', 'WIN' + bits: '1'})
	elif names & set(['OSX', '_OSX']):
		ext = '.dylib'
		conditionals.update({'OSXALL': '1', 'OSX' + bits: '1', 'POSIX': '1'})
	else: # Linux and Android
		conditionals.update({'LINUX': '1', 'LINUXALL': '1', 'LINUX' + bits: '1', 'POSIX': '1'})
	macros.update({'_DLL_EXT': ext, 'OUTDLLEXT': ext, 'PLATFORM': 'linux' + bits})
	return conditionals, macros

def parse_project(vpcs, basedir, defines=(), sdk=False, configuration='Release'):
	_dir_cache.clear()
	conditionals, macros = platform_setup(defines, sdk)
	macros['SRCDIR'] = basedir
	project = Project(conditionals, macros, configuration, sdk)
	for vpc in vpcs:
		project.load(fix_case(vpc))
	return project.result()

def parse_vpcs(env, vpcs, basedir, sdk=False, conditionals=(), configuration='Release'):
	back_path = os.path.abspath('.')
	os.chdir(env.SUBPROJECT_PATH[0])
	try:
		result = parse_project(vpcs, basedir, list(env.DEFINES) + list(conditionals), sdk, configuration)
	finally:
		os.chdir(back_path)
	for warning in result['warnings']:
		print('vpc: ' + warning)
	return result

def main():
	import argparse, json
	parser = argparse.ArgumentParser(description='Dump what a set of VPC scripts would build')
	parser.add_argument('vpcs', nargs='+')
	parser.add_argument('--srcdir', default='../..')
	parser.add_argument('--sdk', action='store_true')
	parser.add_argument('--debug', action='store_true')
	parser.add_argument('-D', dest='defines', action='append', default=[])
	args = parser.parse_args()
	result = parse_project(args.vpcs, args.srcdir, args.defines, args.sdk,
		'Debug' if args.debug else 'Release')
	result['missing'] = [p for p in result['sources'] + result['protos'] if not os.path.isfile(p)]
	print(json.dumps(result, indent=1))

if __name__ == '__main__':
	main()
